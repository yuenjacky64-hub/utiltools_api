package com.example.utiltools.crypto;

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
import com.example.utiltools.crypto.dto.UrlParseRequest;
import com.example.utiltools.crypto.dto.UrlParseResponse;
import com.example.utiltools.crypto.dto.UrlQueryParameter;
import com.example.utiltools.crypto.dto.UrlRequest;
import com.example.utiltools.crypto.dto.UrlResponse;
import com.example.utiltools.crypto.dto.TotpResponse;
import com.example.utiltools.crypto.dto.UuidInspectResponse;
import com.example.utiltools.crypto.dto.UuidResponse;
import com.example.utiltools.crypto.dto.UuidV5Request;
import com.example.utiltools.crypto.dto.UuidV5Response;
import com.example.utiltools.crypto.dto.UuidV3Request;
import com.example.utiltools.crypto.dto.UuidV3Response;
import com.example.utiltools.crypto.service.CryptoService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.math.BigInteger;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CryptoServiceTest {

    private static final long FIXED_CLOCK_MILLIS = 0x017F22E279B0L;
    private static final String UUID_V8_PATTERN =
            "^[0-9a-f]{8}-[0-9a-f]{4}-8[0-9a-f]{3}-8[0-9a-f]{3}-[0-9a-f]{12}$";
    private static final String UUID_V1_PATTERN =
            "^[0-9a-f]{8}-[0-9a-f]{4}-1[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$";
    private static final String UUID_V6_PATTERN =
            "^[0-9a-f]{8}-[0-9a-f]{4}-6[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$";
    private static final long UUID_MULTICAST_BIT = 0x0000_0100_0000_0000L;

    private CryptoService cryptoService;

    @BeforeEach
    void setUp() {
        cryptoService = new CryptoService();
    }

    @Test
    @DisplayName("Should generate accurate SHA-256 hash for 'Hello World'")
    void shouldGenerateSha256() {
        HashRequest request = new HashRequest("SHA-256", "Hello World", null);
        HashResponse response = cryptoService.hash(request);

        // Standard SHA-256 of "Hello World"
        assertThat(response.digest()).isEqualTo("a591a6d40bf420404a011733cfb7b190d62c65bf0bcda32b57b277d9ad9f146e");
        assertThat(response.algorithm()).isEqualTo("SHA-256");
        assertThat(response.isHmac()).isFalse();
    }

    @Test
    @DisplayName("Should generate accurate HMAC-SHA256 when secretKey is provided")
    void shouldGenerateHmacSha256() {
        HashRequest request = new HashRequest("SHA-256", "Hello World", "secret-key");
        HashResponse response = cryptoService.hash(request);

        assertThat(response.digest()).isNotBlank();
        assertThat(response.isHmac()).isTrue();
        assertThat(response.algorithm()).isEqualTo("HmacSHA256");
    }

    @Test
    @DisplayName("Should enforce the 8192-character content and secretKey caps on hash")
    void shouldEnforceHashContentAndSecretKeyCaps() {
        String atCap = "a".repeat(8192);
        String overCap = "a".repeat(8193);

        assertThatThrownBy(() -> cryptoService.hash(new HashRequest("SHA-256", overCap, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content must be at most 8192 characters");

        assertThatThrownBy(() -> cryptoService.hash(new HashRequest("SHA-256", "abc", overCap)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("secretKey must be at most 8192 characters");

        // The guard is ">", not ">=": exactly 8192 characters is still hashed.
        HashResponse digest = cryptoService.hash(new HashRequest("SHA-256", atCap, null));
        assertThat(digest.isHmac()).isFalse();
        assertThat(digest.algorithm()).isEqualTo("SHA-256");
        assertThat(digest.digest()).hasSize(64);

        HashResponse hmac = cryptoService.hash(new HashRequest("SHA-256", "abc", atCap));
        assertThat(hmac.isHmac()).isTrue();
        assertThat(hmac.algorithm()).isEqualTo("HmacSHA256");
    }

    @Test
    @DisplayName("Should generate the NIST SHA-384 vector for 'abc'")
    void hashSha384KnownVector() {
        HashResponse response = cryptoService.hash(new HashRequest("SHA-384", "abc", null));

        assertThat(response.algorithm()).isEqualTo("SHA-384");
        assertThat(response.isHmac()).isFalse();
        assertThat(response.digest())
                .isEqualTo("cb00753f45a35e8bb5a03d699ac65007272c32ab0eded1631a8b605a43ff5bed"
                        + "8086072ba1e7cc2358baeca134c825a7");
    }

    @Test
    @DisplayName("Should treat SHA384 and SHA-384 as the same algorithm and use HmacSHA384 for HMAC")
    void sha384AliasAndHmac() throws Exception {
        HashResponse canonical = cryptoService.hash(new HashRequest("SHA-384", "abc", null));
        HashResponse aliased = cryptoService.hash(new HashRequest("SHA384", "abc", null));

        assertThat(aliased.algorithm()).isEqualTo("SHA-384");
        assertThat(aliased.isHmac()).isFalse();
        assertThat(aliased.digest()).isEqualTo(canonical.digest());

        HashResponse hmac = cryptoService.hash(new HashRequest("SHA384", "abc", "secret-key"));
        assertThat(hmac.algorithm()).isEqualTo("HmacSHA384");
        assertThat(hmac.isHmac()).isTrue();

        Mac reference = Mac.getInstance("HmacSHA384");
        reference.init(new SecretKeySpec("secret-key".getBytes(StandardCharsets.UTF_8), "HmacSHA384"));
        String expected = java.util.HexFormat.of().formatHex(reference.doFinal("abc".getBytes(StandardCharsets.UTF_8)));
        assertThat(hmac.digest()).isEqualTo(expected);
    }

    @Test
    @DisplayName("Should generate the NIST SHA-224 vector for 'abc'")
    void hashSha224KnownVector() {
        HashResponse response = cryptoService.hash(new HashRequest("SHA-224", "abc", null));

        assertThat(response.algorithm()).isEqualTo("SHA-224");
        assertThat(response.isHmac()).isFalse();
        assertThat(response.digest())
                .isEqualTo("23097d223405d8228642a477bda255b32aadbce4bda0b3f7e36c9da7");
        assertThat(response.digest()).hasSize(56);
    }

    @Test
    @DisplayName("Should treat SHA224 and SHA-224 as the same algorithm and use HmacSHA224 for HMAC")
    void sha224AliasCanonicalises() throws Exception {
        HashResponse canonical = cryptoService.hash(new HashRequest("SHA-224", "abc", null));
        HashResponse aliased = cryptoService.hash(new HashRequest("SHA224", "abc", null));
        HashResponse lowerCased = cryptoService.hash(new HashRequest("sha-224", "abc", null));

        assertThat(aliased.algorithm()).isEqualTo("SHA-224");
        assertThat(aliased.isHmac()).isFalse();
        assertThat(aliased.digest()).isEqualTo(canonical.digest());
        assertThat(lowerCased.digest()).isEqualTo(canonical.digest());

        HashResponse hmac = cryptoService.hash(new HashRequest("SHA224", "abc", "secret-key"));
        assertThat(hmac.algorithm()).isEqualTo("HmacSHA224");
        assertThat(hmac.isHmac()).isTrue();

        Mac reference = Mac.getInstance("HmacSHA224");
        reference.init(new SecretKeySpec("secret-key".getBytes(StandardCharsets.UTF_8), "HmacSHA224"));
        String expected = java.util.HexFormat.of().formatHex(reference.doFinal("abc".getBytes(StandardCharsets.UTF_8)));
        assertThat(hmac.digest()).isEqualTo(expected);
    }

    @Test
    @DisplayName("Should generate the NIST SHA-512/224 and SHA-512/256 vectors for 'abc' and canonicalise the aliases")
    void hashSha512TruncatedKnownVectorsAndAliases() {
        HashResponse sha512_224 = cryptoService.hash(new HashRequest("SHA-512/224", "abc", null));

        assertThat(sha512_224.algorithm()).isEqualTo("SHA-512/224");
        assertThat(sha512_224.isHmac()).isFalse();
        assertThat(sha512_224.digest())
                .isEqualTo("4634270f707b6a54daae7530460842e20e37ed265ceee9a43e8924aa")
                .hasSize(56);

        HashResponse sha512_256 = cryptoService.hash(new HashRequest("SHA-512/256", "abc", null));

        assertThat(sha512_256.algorithm()).isEqualTo("SHA-512/256");
        assertThat(sha512_256.isHmac()).isFalse();
        assertThat(sha512_256.digest())
                .isEqualTo("53048e2681941ef99b2e29b76b4c7dabe4c2d0c634fc6d46e0e2f13107e7af23")
                .hasSize(64);

        // SHA512/224 and sha-512/224 are the same algorithm as SHA-512/224 and report the canonical name.
        HashResponse aliased224 = cryptoService.hash(new HashRequest("SHA512/224", "abc", null));
        HashResponse lowerCased224 = cryptoService.hash(new HashRequest("sha-512/224", "abc", null));

        assertThat(aliased224.algorithm()).isEqualTo("SHA-512/224");
        assertThat(aliased224.isHmac()).isFalse();
        assertThat(aliased224.digest()).isEqualTo(sha512_224.digest());
        assertThat(lowerCased224.algorithm()).isEqualTo("SHA-512/224");
        assertThat(lowerCased224.digest()).isEqualTo(sha512_224.digest());

        // SHA512/256 and sha512/256 are the same algorithm as SHA-512/256.
        HashResponse aliased256 = cryptoService.hash(new HashRequest("SHA512/256", "abc", null));
        HashResponse lowerCased256 = cryptoService.hash(new HashRequest("sha512/256", "abc", null));

        assertThat(aliased256.algorithm()).isEqualTo("SHA-512/256");
        assertThat(aliased256.isHmac()).isFalse();
        assertThat(aliased256.digest()).isEqualTo(sha512_256.digest());
        assertThat(lowerCased256.algorithm()).isEqualTo("SHA-512/256");
        assertThat(lowerCased256.digest()).isEqualTo(sha512_256.digest());
    }

    @Test
    @DisplayName("Should report HmacSHA512/224 and HmacSHA512/256 and match the JDK Mac reference byte for byte")
    void sha512TruncatedHmacMatchesJdkReference() throws Exception {
        String[][] cases = {
                {"SHA512/224", "HmacSHA512/224",
                        "f5f48b642f50a49ac54b963fc6ed8e5c9163a2e5e1124a95675c6ee3"},
                {"SHA-512/256", "HmacSHA512/256",
                        "f5ed9d4a4ddbfa7e4068e252a4fb4cca842b3a269a495118c841a1b430451dac"}
        };

        for (String[] testCase : cases) {
            HashResponse hmac = cryptoService.hash(new HashRequest(testCase[0], "abc", "secret-key"));

            assertThat(hmac.algorithm()).isEqualTo(testCase[1]);
            assertThat(hmac.isHmac()).isTrue();
            assertThat(hmac.digest()).isEqualTo(testCase[2]);

            // Independent JDK reference: a fresh Mac over the same UTF-8 content and key.
            Mac reference = Mac.getInstance(testCase[1]);
            reference.init(new SecretKeySpec("secret-key".getBytes(StandardCharsets.UTF_8), testCase[1]));
            String expected = java.util.HexFormat.of()
                    .formatHex(reference.doFinal("abc".getBytes(StandardCharsets.UTF_8)));

            assertThat(hmac.digest()).isEqualTo(expected);

            // The verify path reuses the same canonicalisation and HMAC name.
            HmacVerifyResponse verdict =
                    cryptoService.hmacVerify(new HmacVerifyRequest(testCase[0], "abc", "secret-key", expected));
            assertThat(verdict.algorithm()).isEqualTo(testCase[1]);
            assertThat(verdict.valid()).isTrue();
        }
    }

    @Test
    @DisplayName("Should reject an unsupported hash algorithm")
    void rejectUnsupportedAlgorithm() {
        assertThatThrownBy(() -> cryptoService.hash(new HashRequest("SHA-512X", "abc", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unsupported hash algorithm: SHA-512X. Supported: SHA-224, SHA-256, SHA-384, SHA-512, SHA-512/224, SHA-512/256, SHA3-256, SHA3-384, SHA3-512, MD5, SHA-1.");
        assertThatThrownBy(() -> cryptoService.hash(new HashRequest("SHA3-224", "abc", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported hash algorithm");
    }

    @Test
    @DisplayName("Should generate the FIPS 202 SHA-3 vectors for 'abc'")
    void hashSha3KnownVectors() {
        HashResponse sha3_256 = cryptoService.hash(new HashRequest("SHA3-256", "abc", null));
        assertThat(sha3_256.algorithm()).isEqualTo("SHA3-256");
        assertThat(sha3_256.isHmac()).isFalse();
        assertThat(sha3_256.digest())
                .isEqualTo("3a985da74fe225b2045c172d6bd390bd855f086e3e9d525b46bfe24511431532");
        assertThat(sha3_256.digest()).hasSize(64);

        HashResponse sha3_384 = cryptoService.hash(new HashRequest("SHA3-384", "abc", null));
        assertThat(sha3_384.algorithm()).isEqualTo("SHA3-384");
        assertThat(sha3_384.isHmac()).isFalse();
        assertThat(sha3_384.digest())
                .isEqualTo("ec01498288516fc926459f58e2c6ad8df9b473cb0fc08c2596da7cf0e49be4b2"
                        + "98d88cea927ac7f539f1edf228376d25");
        assertThat(sha3_384.digest()).hasSize(96);

        HashResponse sha3_512 = cryptoService.hash(new HashRequest("SHA3-512", "abc", null));
        assertThat(sha3_512.algorithm()).isEqualTo("SHA3-512");
        assertThat(sha3_512.isHmac()).isFalse();
        assertThat(sha3_512.digest())
                .isEqualTo("b751850b1a57168a5693cd924b6b096e08f621827444f70d884f5d0240d2712e"
                        + "10e116e9192af3c91a7ec57647e3934057340b4cf408d5a56592f8274eec53f0");
        assertThat(sha3_512.digest()).hasSize(128);

        // Case-insensitive spellings canonicalise to the same digest and algorithm name.
        assertThat(cryptoService.hash(new HashRequest("sha3-256", "abc", null)))
                .isEqualTo(sha3_256);
        assertThat(cryptoService.hash(new HashRequest("Sha3-384", "abc", null)))
                .isEqualTo(sha3_384);
        assertThat(cryptoService.hash(new HashRequest("Sha3-512", "abc", null)))
                .isEqualTo(sha3_512);
    }

    @Test
    @DisplayName("Should use HmacSHA3-256/384/512 as the JCE name for SHA-3 HMAC generation")
    void sha3HmacUsesHmacSha3Names() throws Exception {
        for (String standard : new String[] {"SHA3-256", "SHA3-384", "SHA3-512"}) {
            String jceName = "Hmac" + standard;
            HashResponse hmac = cryptoService.hash(new HashRequest(standard, "abc", "secret-key"));

            assertThat(hmac.algorithm()).isEqualTo(jceName);
            assertThat(hmac.isHmac()).isTrue();

            Mac reference = Mac.getInstance(jceName);
            reference.init(new SecretKeySpec("secret-key".getBytes(StandardCharsets.UTF_8), jceName));
            String expected = java.util.HexFormat.of()
                    .formatHex(reference.doFinal("abc".getBytes(StandardCharsets.UTF_8)));
            assertThat(hmac.digest()).isEqualTo(expected);
        }

        // Lower-case and mixed-case SHA-3 spellings canonicalise identically for HMAC too.
        assertThat(cryptoService.hash(new HashRequest("sha3-256", "abc", "secret-key")).digest())
                .isEqualTo(cryptoService.hash(new HashRequest("SHA3-256", "abc", "secret-key")).digest());
        assertThat(cryptoService.hash(new HashRequest("Sha3-512", "abc", "secret-key")).digest())
                .isEqualTo(cryptoService.hash(new HashRequest("SHA3-512", "abc", "secret-key")).digest());
    }

    @Test
    @DisplayName("Should answer valid=false for a well-formed but wrong SHA-3 HMAC signature")
    void hmacVerifySha3WrongSignatureIsFalse() {
        String correctSignature = "2a9900dc9f1cba750b986ec942278bc478c0642afc686546c0ffccb96ed2f5fa"
                + "a6bf2ade8f668055dbc041ad243284882d4163d417e7e591f635e6e776b4938d";
        String wrongSignature = "3a9900dc9f1cba750b986ec942278bc478c0642afc686546c0ffccb96ed2f5fa"
                + "a6bf2ade8f668055dbc041ad243284882d4163d417e7e591f635e6e776b4938d";

        HmacVerifyResponse matching = cryptoService.hmacVerify(
                new HmacVerifyRequest("SHA3-512", "abc", "secret-key", correctSignature));
        assertThat(matching.algorithm()).isEqualTo("HmacSHA3-512");
        assertThat(matching.valid()).isTrue();

        HmacVerifyResponse mismatching = cryptoService.hmacVerify(
                new HmacVerifyRequest("SHA3-512", "abc", "secret-key", wrongSignature));
        assertThat(mismatching.algorithm()).isEqualTo("HmacSHA3-512");
        assertThat(mismatching.valid()).isFalse();
    }

    @Test
    @DisplayName("Should percent-encode in COMPONENT, PATH and FORM modes")
    void shouldPercentEncodeInEachMode() {
        String content = "a b/c?d=\u00e9";

        assertThat(cryptoService.url(new UrlRequest("ENCODE", content, "COMPONENT")).result())
                .isEqualTo("a%20b%2Fc%3Fd%3D%C3%A9");
        assertThat(cryptoService.url(new UrlRequest("ENCODE", content, "PATH")).result())
                .isEqualTo("a%20b/c%3Fd%3D%C3%A9");
        assertThat(cryptoService.url(new UrlRequest("ENCODE", content, "FORM")).result())
                .isEqualTo("a+b%2Fc%3Fd%3D%C3%A9");

        for (String mode : List.of("COMPONENT", "PATH", "FORM")) {
            UrlResponse response = cryptoService.url(new UrlRequest("encode", "AZaz09-._~", mode));
            assertThat(response.result()).isEqualTo("AZaz09-._~");
            assertThat(response.action()).isEqualTo("ENCODE");
            assertThat(response.mode()).isEqualTo(mode);
        }

        // INV-2: a literal `+` is never emitted unescaped outside FORM's space spelling,
        // so decode can never confuse it with a form space.
        for (String mode : List.of("COMPONENT", "PATH", "FORM")) {
            assertThat(cryptoService.url(new UrlRequest("ENCODE", "a+b", mode)).result())
                    .isEqualTo("a%2Bb");
        }
    }

    @Test
    @DisplayName("Should default a missing mode to COMPONENT and normalise case")
    void shouldDefaultUrlModeToComponent() {
        UrlResponse response = cryptoService.url(new UrlRequest("encode", "a b", null));

        assertThat(response.mode()).isEqualTo("COMPONENT");
        assertThat(response.result()).isEqualTo("a%20b");

        assertThat(cryptoService.url(new UrlRequest("encode", "a b", "  ")).mode()).isEqualTo("COMPONENT");
        assertThat(cryptoService.url(new UrlRequest("ENCODE", "a b", "path")).result()).isEqualTo("a%20b");
        assertThat(cryptoService.url(new UrlRequest("ENCODE", "a b", "form")).result()).isEqualTo("a+b");
    }

    @Test
    @DisplayName("Should decode each mode back to the original content with mode-specific plus handling")
    void shouldDecodeRoundTripWithModeSpecificPlus() {
        String content = "a b/c?d=\u00e9";

        assertThat(cryptoService.url(new UrlRequest("DECODE", "a%20b%2Fc%3Fd%3D%C3%A9", "COMPONENT")).result())
                .isEqualTo(content);
        assertThat(cryptoService.url(new UrlRequest("DECODE", "a%20b/c%3Fd%3D%C3%A9", "PATH")).result())
                .isEqualTo(content);
        assertThat(cryptoService.url(new UrlRequest("DECODE", "a+b%2Fc%3Fd%3D%C3%A9", "FORM")).result())
                .isEqualTo(content);

        assertThat(cryptoService.url(new UrlRequest("DECODE", "a+b", "FORM")).result()).isEqualTo("a b");
        assertThat(cryptoService.url(new UrlRequest("DECODE", "a+b", "COMPONENT")).result()).isEqualTo("a+b");
        assertThat(cryptoService.url(new UrlRequest("DECODE", "a+b", "PATH")).result()).isEqualTo("a+b");
        for (String mode : List.of("COMPONENT", "PATH", "FORM")) {
            assertThat(cryptoService.url(new UrlRequest("DECODE", "%2B", mode)).result()).isEqualTo("+");
        }
        assertThat(cryptoService.url(new UrlRequest("DECODE", "%2f", "COMPONENT")).result()).isEqualTo("/");
    }

    @Test
    @DisplayName("Should reject truncated or non-hex percent escapes with IllegalArgumentException")
    void shouldRejectMalformedPercentEscape() {
        for (String malformed : List.of("%2", "%ZZ", "abc%4", "abc%g0", "%")) {
            assertThatThrownBy(() -> cryptoService.url(new UrlRequest("DECODE", malformed, "COMPONENT")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Invalid percent-encoding");
        }
    }

    @Test
    @DisplayName("Should reject undecodable UTF-8 byte sequences with IllegalArgumentException")
    void shouldRejectUndecodableUtf8() {
        for (String malformed : List.of("%E9", "%C3", "%FF", "%C0%AF")) {
            assertThatThrownBy(() -> cryptoService.url(new UrlRequest("DECODE", malformed, "COMPONENT")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Invalid UTF-8 sequence");
        }
    }

    @Test
    @DisplayName("Should reject an unknown action or mode with IllegalArgumentException")
    void shouldRejectUnknownUrlActionAndMode() {
        assertThatThrownBy(() -> cryptoService.url(new UrlRequest("SCRAMBLE", "abc", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid action");
        assertThatThrownBy(() -> cryptoService.url(new UrlRequest("ENCODE", "abc", "SEGMENT")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid mode");
    }

    @Test
    @DisplayName("Should decompose an absolute URL with userInfo, port, duplicate parameters and fragment")
    void shouldParseUrlComponents() {
        UrlParseResponse response = cryptoService.parseUrl(new UrlParseRequest(
                "https://alice:s3cr3t@example.com:8443/a/b%20c?tag=one&tag=two&flag&empty=&q=a+b#frag"));

        assertThat(response.scheme()).isEqualTo("https");
        assertThat(response.userInfo()).isEqualTo("alice:s3cr3t");
        assertThat(response.host()).isEqualTo("example.com");
        assertThat(response.port()).isEqualTo(8443);
        assertThat(response.path()).isEqualTo("/a/b%20c");
        assertThat(response.query()).isEqualTo("tag=one&tag=two&flag&empty=&q=a+b");
        assertThat(response.fragment()).isEqualTo("frag");
        assertThat(response.parameters()).containsExactly(
                new UrlQueryParameter("tag", "one"),
                new UrlQueryParameter("tag", "two"),
                new UrlQueryParameter("flag", ""),
                new UrlQueryParameter("empty", ""),
                new UrlQueryParameter("q", "a b"));
    }

    @Test
    @DisplayName("Should return null for absent components and an empty parameter list")
    void shouldParseAbsoluteUrlWithoutOptionalComponents() {
        UrlParseResponse response = cryptoService.parseUrl(new UrlParseRequest("https://example.com"));

        assertThat(response.scheme()).isEqualTo("https");
        assertThat(response.userInfo()).isNull();
        assertThat(response.host()).isEqualTo("example.com");
        assertThat(response.port()).isNull();
        assertThat(response.path()).isNull();
        assertThat(response.query()).isNull();
        assertThat(response.fragment()).isNull();
        assertThat(response.parameters()).isEmpty();
    }

    @Test
    @DisplayName("Should parse a relative hierarchical URL")
    void shouldParseRelativeUrl() {
        UrlParseResponse response = cryptoService.parseUrl(new UrlParseRequest("/api/v1/items?limit=10&limit=20"));

        assertThat(response.scheme()).isNull();
        assertThat(response.userInfo()).isNull();
        assertThat(response.host()).isNull();
        assertThat(response.port()).isNull();
        assertThat(response.path()).isEqualTo("/api/v1/items");
        assertThat(response.query()).isEqualTo("limit=10&limit=20");
        assertThat(response.fragment()).isNull();
        assertThat(response.parameters()).containsExactly(
                new UrlQueryParameter("limit", "10"),
                new UrlQueryParameter("limit", "20"));
    }

    @Test
    @DisplayName("Should decode '+' as space and '%2B' as a literal plus")
    void shouldDistinguishPlusFromEncodedPlus() {
        UrlParseResponse response = cryptoService.parseUrl(new UrlParseRequest("/search?a=1+2&b=x%2By&c=%C3%A9"));

        assertThat(response.parameters()).containsExactly(
                new UrlQueryParameter("a", "1 2"),
                new UrlQueryParameter("b", "x+y"),
                new UrlQueryParameter("c", "\u00e9"));
    }

    @Test
    @DisplayName("Should return an empty parameter list for empty and missing queries")
    void shouldParseEmptyAndMissingQuery() {
        UrlParseResponse withEmptyQuery = cryptoService.parseUrl(new UrlParseRequest("/path?"));
        assertThat(withEmptyQuery.query()).isNull();
        assertThat(withEmptyQuery.parameters()).isEmpty();

        UrlParseResponse withSeparatorOnly = cryptoService.parseUrl(new UrlParseRequest("/path?&&"));
        assertThat(withSeparatorOnly.parameters()).isEmpty();

        UrlParseResponse withoutQuery = cryptoService.parseUrl(new UrlParseRequest("/path#frag"));
        assertThat(withoutQuery.query()).isNull();
        assertThat(withoutQuery.fragment()).isEqualTo("frag");
        assertThat(withoutQuery.parameters()).isEmpty();
    }

    @Test
    @DisplayName("Should reject malformed URLs, opaque URIs, illegal ports, bad escapes and invalid UTF-8")
    void shouldRejectMalformedUrlParse() {
        for (String malformed : List.of(
                "https://example.com/a b",
                "https://exa mple.com/",
                "https://example.com:99999999/path",
                "mailto:alice@example.com",
                "urn:isbn:0451450523")) {
            assertThatThrownBy(() -> cryptoService.parseUrl(new UrlParseRequest(malformed)))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        assertThatThrownBy(() -> cryptoService.parseUrl(new UrlParseRequest("/path?a=%2")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Malformed URL");
        assertThatThrownBy(() -> cryptoService.parseUrl(new UrlParseRequest("/path?a=%ZZ")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Malformed URL");
        assertThatThrownBy(() -> cryptoService.parseUrl(new UrlParseRequest("/path/caf%C3")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid UTF-8 sequence");
        assertThatThrownBy(() -> cryptoService.parseUrl(new UrlParseRequest("/path?a=%FF")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid UTF-8 sequence");
        assertThatThrownBy(() -> cryptoService.parseUrl(new UrlParseRequest("  ")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("url is required");
    }

    @Test
    @DisplayName("Should accept 128 query parameters and reject 129 without truncating")
    void shouldRejectUrlWithTooManyQueryParameters() {
        UrlParseResponse response = cryptoService.parseUrl(new UrlParseRequest(urlWithParameters(128)));

        assertThat(response.parameters()).hasSize(128);
        assertThat(response.parameters().get(0)).isEqualTo(new UrlQueryParameter("p0", "0"));
        assertThat(response.parameters().get(127)).isEqualTo(new UrlQueryParameter("p127", "127"));

        // Empty pairs ("a=1&&b=2", a trailing "&") are not parameters and must not consume the budget.
        assertThat(cryptoService.parseUrl(new UrlParseRequest(urlWithParameters(128) + "&&")).parameters())
                .hasSize(128);

        assertThatThrownBy(() -> cryptoService.parseUrl(new UrlParseRequest(urlWithParameters(129))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("more than 128 query parameters");
    }

    private static String urlWithParameters(int count) {
        StringBuilder url = new StringBuilder("/path?");
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                url.append('&');
            }
            url.append('p').append(i).append('=').append(i);
        }
        return url.toString();
    }

    @Test
    @DisplayName("Should throw IllegalArgumentException when unsupported algorithm is provided")
    void shouldThrowOnUnsupportedAlgorithm() {
        HashRequest request = new HashRequest("INVALID-ALG", "Hello World", null);
        assertThatThrownBy(() -> cryptoService.hash(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported hash algorithm");
    }

    @Test
    @DisplayName("Should encode and decode Base64 correctly")
    void shouldEncodeAndDecodeBase64() {
        Base64Request encodeReq = new Base64Request("ENCODE", "Hello, UtilTools API!", false);
        Base64Response encodeRes = cryptoService.base64(encodeReq);
        assertThat(encodeRes.result()).isEqualTo("SGVsbG8sIFV0aWxUb29scyBBUEkh");

        Base64Request decodeReq = new Base64Request("DECODE", "SGVsbG8sIFV0aWxUb29scyBBUEkh", false);
        Base64Response decodeRes = cryptoService.base64(decodeReq);
        assertThat(decodeRes.result()).isEqualTo("Hello, UtilTools API!");
    }

    @Test
    @DisplayName("base64 - should enforce the 8192-character cap in the service guard")
    void base64ShouldEnforceContentCapInServiceGuard() {
        String atCap = "a".repeat(8192);
        assertThat(cryptoService.base64(new Base64Request("ENCODE", atCap, false)).result()).isNotEmpty();
        // Exact-cap round-trip is decode-side only: encode output is always longer than the input, so a
        // 8192-character input cannot round-trip back through an 8192-cap decoder. 6144 bytes encode to
        // exactly 8192 standard-Base64 characters (2048 triples, no padding), so DECODE of an
        // 8192-character string returns the original.
        String payload = "a".repeat(6144);
        String atCapEncoded = cryptoService.base64(new Base64Request("ENCODE", payload, false)).result();
        assertThat(atCapEncoded).hasSize(8192);
        assertThat(cryptoService.base64(new Base64Request("DECODE", atCapEncoded, false)).result())
                .isEqualTo(payload);

        String overCap = "a".repeat(8193);
        assertThatThrownBy(() -> cryptoService.base64(new Base64Request("ENCODE", overCap, false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content must be at most 8192 characters");
        assertThatThrownBy(() -> cryptoService.base64(new Base64Request("DECODE", "A".repeat(8193), false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content must be at most 8192 characters");
        // urlSafe = true at 8193 proves the guard runs ahead of encoder/decoder selection.
        assertThatThrownBy(() -> cryptoService.base64(new Base64Request("ENCODE", overCap, true)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content must be at most 8192 characters");
    }

    @Test
    @DisplayName("base64 - DECODE should reject invalid UTF-8 bytes in both alphabets")
    void base64DecodeShouldRejectInvalidUtf8Bytes() {
        byte[][] invalidPayloads = {
                {(byte) 0xC3, (byte) 0x28},
                {(byte) 0xFF},
                {(byte) 0xE2, (byte) 0x82}
        };
        for (byte[] payload : invalidPayloads) {
            for (boolean urlSafe : new boolean[] {false, true}) {
                // The payload is produced by the matching encoder, so the alphabet gate passes and
                // only the strict UTF-8 check can reject it.
                String encoded = urlSafe
                        ? Base64.getUrlEncoder().encodeToString(payload)
                        : Base64.getEncoder().encodeToString(payload);
                assertThatThrownBy(() -> cryptoService.base64(new Base64Request("DECODE", encoded, urlSafe)))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("Invalid Base64 content: decoded bytes are not valid UTF-8")
                        .hasMessageNotContaining("\uFFFD")
                        .satisfies(e -> assertThat(e.getMessage()
                                .split("Invalid Base64 content:", -1).length - 1).isEqualTo(1));
            }
        }
    }

    @Test
    @DisplayName("base64 - should round-trip multibyte UTF-8 text in both alphabets")
    void base64ShouldRoundTripMultibyteUtf8Text() {
        String text = "héllo — 世界 🌍";
        for (boolean urlSafe : new boolean[] {false, true}) {
            String encoded = cryptoService.base64(new Base64Request("ENCODE", text, urlSafe)).result();
            assertThat(cryptoService.base64(new Base64Request("DECODE", encoded, urlSafe)).result())
                    .isEqualTo(text);
        }
        // An ASCII-only payload still decodes unchanged.
        assertThat(cryptoService.base64(new Base64Request("DECODE", "SGVsbG8gV29ybGQ=", false)).result())
                .isEqualTo("Hello World");
    }

    @Test
    @DisplayName("base64 - strict decode should keep trimming, ENCODE output and action validation intact")
    void base64ShouldPreserveGuardsAlongsideStrictDecode() {
        String encoded = cryptoService.base64(new Base64Request("ENCODE", "Hello World", false)).result();
        // Decode input is still trimmed before Base64 decoding.
        assertThat(cryptoService.base64(new Base64Request("DECODE", "  " + encoded + "  ", false)).result())
                .isEqualTo("Hello World");
        // ENCODE output is unchanged.
        assertThat(cryptoService.base64(new Base64Request("ENCODE", "Hello World", false)).result())
                .isEqualTo("SGVsbG8gV29ybGQ=");
        // Unknown actions still fail with the action message, not the Base64 message.
        assertThatThrownBy(() -> cryptoService.base64(new Base64Request("ROT13", encoded, false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid action: ROT13. Expected ENCODE or DECODE.")
                .hasMessageNotContaining("Invalid Base64 content:");
    }

    @Test
    @DisplayName("url - should enforce the 8192-character cap in the service guard")
    void urlShouldEnforceContentCapInServiceGuard() {
        // At-cap input is legal on both paths and still encodes/decodes correctly.
        String atCap = "a".repeat(8192);
        assertThat(cryptoService.url(new UrlRequest("ENCODE", atCap, "COMPONENT")).result()).isEqualTo(atCap);
        String atCapForm = "a%20".repeat(2048);
        assertThat(atCapForm).hasSize(8192);
        assertThat(cryptoService.url(new UrlRequest("DECODE", atCapForm, "FORM")).result())
                .isEqualTo("a ".repeat(2048));

        String overCap = "a".repeat(8193);
        assertThatThrownBy(() -> cryptoService.url(new UrlRequest("ENCODE", overCap, "COMPONENT")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content must be at most 8192 characters");
        assertThatThrownBy(() -> cryptoService.url(new UrlRequest("DECODE", overCap, "COMPONENT")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content must be at most 8192 characters");
        // The guard precedes mode resolution and action resolution: an over-cap request with a bogus
        // mode/action must report the cap, never "Invalid mode:" / "Invalid action:".
        assertThatThrownBy(() -> cryptoService.url(new UrlRequest("ENCODE", overCap, "BOGUS")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content must be at most 8192 characters")
                .hasMessageNotContaining("Invalid mode:");
        assertThatThrownBy(() -> cryptoService.url(new UrlRequest("BOGUS", overCap, "COMPONENT")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content must be at most 8192 characters")
                .hasMessageNotContaining("Invalid action:");
    }

    @Test
    @DisplayName("Should generate requested number of valid UUIDs")
    void shouldGenerateUuids() {
        UuidResponse standard = cryptoService.generateUuids(3, false);
        assertThat(standard.count()).isEqualTo(3);
        assertThat(standard.uuids()).hasSize(3);
        assertThat(standard.uuids().getFirst()).matches("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");

        UuidResponse compact = cryptoService.generateUuids(2, true);
        assertThat(compact.count()).isEqualTo(2);
        assertThat(compact.uuids().getFirst()).matches("^[0-9a-f]{32}$");
    }

    @Test
    @DisplayName("Should inspect canonical and compact UUIDs and report version, variant and normalised forms")
    void shouldInspectCanonicalAndCompactUuids() {
        UuidInspectResponse canonical = cryptoService.inspectUuid("550e8400-e29b-41d4-a716-446655440000");
        assertThat(canonical.canonical()).isEqualTo("550e8400-e29b-41d4-a716-446655440000");
        assertThat(canonical.compact()).isEqualTo("550e8400e29b41d4a716446655440000");
        assertThat(canonical.version()).isEqualTo(4);
        assertThat(canonical.variant()).isEqualTo("RFC_4122");
        assertThat(canonical.unixTimestampMillis()).isNull();

        UuidInspectResponse upperCompact = cryptoService.inspectUuid("  550E8400E29B41D4A716446655440000  ");
        assertThat(upperCompact).isEqualTo(canonical);

        UuidInspectResponse ncs = cryptoService.inspectUuid("ffffffff-0000-1000-0000-000000000000");
        assertThat(ncs.version()).isEqualTo(1);
        assertThat(ncs.variant()).isEqualTo("NCS");
    }

    @Test
    @DisplayName("shouldInspectV7RecoversMillisPrefix")
    void shouldInspectV7RecoversMillisPrefix() {
        CryptoService fixedClockService = new CryptoService(
                Clock.fixed(Instant.ofEpochMilli(FIXED_CLOCK_MILLIS), ZoneOffset.UTC));
        String compactV7 = fixedClockService.generateUuids(1, true, "V7").uuids().getFirst();

        UuidInspectResponse inspect = fixedClockService.inspectUuid(compactV7);
        assertThat(inspect.version()).isEqualTo(7);
        assertThat(inspect.variant()).isEqualTo("RFC_4122");
        assertThat(inspect.unixTimestampMillis()).isEqualTo(FIXED_CLOCK_MILLIS);
        assertThat(inspect.compact()).isEqualTo(compactV7);
        assertThat(inspect.canonical())
                .isEqualTo(compactV7.substring(0, 8) + "-"
                        + compactV7.substring(8, 12) + "-"
                        + compactV7.substring(12, 16) + "-"
                        + compactV7.substring(16, 20) + "-"
                        + compactV7.substring(20));
    }

    @Test
    @DisplayName("Should report the recovered Gregorian millisecond for the UUIDv1 vector")
    void shouldInspectV1VectorReturnsGregorianMillis() {
        UuidInspectResponse inspect = cryptoService.inspectUuid("f81d4fae-7dec-11d0-a765-00a0c91e6bf6");
        assertThat(inspect.version()).isEqualTo(1);
        assertThat(inspect.variant()).isEqualTo("RFC_4122");
        assertThat(inspect.canonical()).isEqualTo("f81d4fae-7dec-11d0-a765-00a0c91e6bf6");
        assertThat(inspect.compact()).isEqualTo("f81d4fae7dec11d0a76500a0c91e6bf6");
        assertThat(inspect.unixTimestampMillis()).isEqualTo(854991792216L);
    }

    @Test
    @DisplayName("Should report the recovered Gregorian millisecond for the UUIDv6 vector")
    void shouldInspectV6VectorReturnsGregorianMillis() {
        UuidInspectResponse inspect = cryptoService.inspectUuid("1EC9414C-232A-6B00-B3C8-9F6BDECED846");
        assertThat(inspect.version()).isEqualTo(6);
        assertThat(inspect.variant()).isEqualTo("RFC_4122");
        assertThat(inspect.canonical()).isEqualTo("1ec9414c-232a-6b00-b3c8-9f6bdeced846");
        assertThat(inspect.compact()).isEqualTo("1ec9414c232a6b00b3c89f6bdeced846");
        assertThat(inspect.unixTimestampMillis()).isEqualTo(1645557742000L);
    }

    @Test
    @DisplayName("shouldInspectTimestampOnlyForTimeBasedVersions")
    void shouldInspectTimestampOnlyForTimeBasedVersions() {
        assertThat(cryptoService.inspectUuid("550e8400-e29b-41d4-a716-446655440000").unixTimestampMillis()).isNull();
        assertThat(cryptoService.inspectUuid("017f22e2-79b0-8ccc-8ddd-0123456789ab").unixTimestampMillis()).isNull();

        assertThat(cryptoService.inspectUuid("f81d4fae-7dec-11d0-a765-00a0c91e6bf6").unixTimestampMillis())
                .isEqualTo(854991792216L);
        assertThat(cryptoService.inspectUuid("1EC9414C-232A-6B00-B3C8-9F6BDECED846").unixTimestampMillis())
                .isEqualTo(1645557742000L);

        String compactV7 = cryptoService.generateUuids(1, true, "V7").uuids().getFirst();
        assertThat(cryptoService.inspectUuid(compactV7).unixTimestampMillis()).isNotNull();

        // Whitelist, not a v4/v8 blacklist: every other version stays opaque.
        for (int version : List.of(0, 2, 3, 5, 8, 9, 10, 11, 12, 13, 14, 15)) {
            UuidInspectResponse inspect = cryptoService.inspectUuid(
                    String.format("00000000-0000-%x000-8000-000000000000", version));
            assertThat(inspect.version()).isEqualTo(version);
            assertThat(inspect.unixTimestampMillis()).as("version %d", version).isNull();
        }
    }

    @Test
    @DisplayName("shouldInspectV1GregorianTicksBeforeUnixEpochAreNegative")
    void shouldInspectV1GregorianTicksBeforeUnixEpochAreNegative() {
        // A single Gregorian tick (1582-10-15); truncation would answer -12219292799999.
        assertThat(cryptoService.inspectUuid("00000001-0000-1000-0000-000000000001").unixTimestampMillis())
                .isEqualTo(-12219292800000L);
        // 4 294 967 295 ticks; truncation would answer -12219292370503.
        assertThat(cryptoService.inspectUuid("ffffffff-0000-1000-0000-000000000000").unixTimestampMillis())
                .isEqualTo(-12219292370504L);
    }

    @Test
    @DisplayName("Should reject blank, 31-hex, non-hex and misplaced-hyphen UUID inspect inputs")
    void shouldRejectInvalidInspectInputs() {
        assertThatThrownBy(() -> cryptoService.inspectUuid(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("value must be a UUID in canonical (8-4-4-4-12) or compact (32-hex) form");
        for (String invalid : List.of("", "   ")) {
            assertThatThrownBy(() -> cryptoService.inspectUuid(invalid))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("value must be a UUID in canonical (8-4-4-4-12) or compact (32-hex) form");
        }
        for (String invalid : List.of(
                "550e8400e29b41d4a71644665544000",
                "550e8400e29b41d4a7164466554400001",
                "550e8400e29b41d4a71644665544000g",
                "550e8-400e29b41d4a716446655440000",
                "550e8400-e29b-41d4-a716-44665544000")) {
            assertThatThrownBy(() -> cryptoService.inspectUuid(invalid))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("value must be a valid UUID in canonical (8-4-4-4-12) or compact (32-hex) form");
        }
    }

    @Test
    @DisplayName("Should generate UUIDv7 with the 48-bit millisecond prefix and version nibble 7 under a fixed clock")
    void shouldGenerateUuidV7WithFixedClock() {
        CryptoService fixedClockService = new CryptoService(
                Clock.fixed(Instant.ofEpochMilli(FIXED_CLOCK_MILLIS), ZoneOffset.UTC));

        List<String> uuids = fixedClockService.generateUuids(5, false, "V7").uuids();
        assertThat(uuids).hasSize(5);

        for (String uuid : uuids) {
            assertThat(uuid).matches("^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$");
            assertThat(uuid.substring(0, 8) + uuid.substring(9, 13)).isEqualTo("017f22e279b0");
            assertThat(uuid.charAt(14)).isEqualTo('7');
            assertThat("89ab").contains(String.valueOf(uuid.charAt(19)));
        }
        assertThat(uuids).isSorted();
        assertThat(uuids.getFirst()).isLessThan(uuids.get(1));
    }

    @Test
    @DisplayName("Should generate duplicate-free UUIDv7 values across threads without clock flake")
    void shouldGenerateDuplicateFreeUuidV7UnderConcurrency() throws Exception {
        CryptoService fixedClockService = new CryptoService(
                Clock.fixed(Instant.ofEpochMilli(FIXED_CLOCK_MILLIS), ZoneOffset.UTC));

        int threads = 8;
        int mintsPerThread = 10000;
        Set<String> collected = ConcurrentHashMap.newKeySet();
        List<List<String>> perThread = new ArrayList<>(threads);
        for (int i = 0; i < threads; i++) {
            perThread.add(new ArrayList<>(mintsPerThread));
        }

        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int t = 0; t < threads; t++) {
                List<String> sink = perThread.get(t);
                pool.execute(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < mintsPerThread; i++) {
                            String id = fixedClockService.generateUuidV7().toString();
                            collected.add(id);
                            sink.add(id);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertThat(done.await(60, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        int total = threads * mintsPerThread;
        assertThat(collected).hasSize(total);
        assertThat(perThread).allSatisfy(list -> assertThat(list).hasSize(mintsPerThread));

        for (List<String> list : perThread) {
            for (int i = 1; i < list.size(); i++) {
                String previous = list.get(i - 1);
                String current = list.get(i);
                long currentMillis = timestampMillis(current);
                long previousMillis = timestampMillis(previous);
                assertThat(currentMillis)
                        .as("millis must not regress for %s -> %s", previous, current)
                        .isGreaterThanOrEqualTo(previousMillis);
                if (currentMillis == previousMillis) {
                    assertThat(sequence(current))
                            .as("seq must not regress inside one millisecond for %s -> %s", previous, current)
                            .isGreaterThanOrEqualTo(sequence(previous));
                }
            }
        }
    }

    @Test
    @DisplayName("Should never regress the counter when the clock steps backwards")
    void shouldNeverRegressCounterWhenClockGoesBackwards() {
        MutableClock mutableClock = new MutableClock(Instant.ofEpochMilli(FIXED_CLOCK_MILLIS));
        CryptoService service = new CryptoService(mutableClock);

        String first = service.generateUuidV7().toString();
        mutableClock.set(Instant.ofEpochMilli(FIXED_CLOCK_MILLIS - 60_000L));
        String second = service.generateUuidV7().toString();

        assertThat(timestampMillis(second)).isGreaterThanOrEqualTo(timestampMillis(first));
        assertThat(second).isGreaterThan(first);
        assertThat(second.charAt(14)).isEqualTo('7');
    }

    @Test
    @DisplayName("Should generate UUIDv8 with the millisecond prefix, version nibble 8 and ascending counters")
    void shouldGenerateUuidV8WithFixedClock() {
        CryptoService fixedClockService = new CryptoService(
                Clock.fixed(Instant.ofEpochMilli(FIXED_CLOCK_MILLIS), ZoneOffset.UTC));

        UuidResponse response = fixedClockService.generateUuids(5, false, "V8");
        List<String> uuids = response.uuids();
        assertThat(response.version()).isEqualTo("V8");
        assertThat(uuids).hasSize(5);

        List<Long> counters = new ArrayList<>(uuids.size());
        for (String uuid : uuids) {
            assertThat(uuid).matches(UUID_V8_PATTERN);
            assertThat(uuid).startsWith("017f22e2-79b0-");
            assertThat(timestampMillis(uuid)).isEqualTo(FIXED_CLOCK_MILLIS);
            assertThat(uuid.charAt(14)).isEqualTo('8');
            assertThat(uuid.substring(15, 18)).isEqualTo("000");
            assertThat(uuid.charAt(19)).isEqualTo('8');
            long counter = counterLow16(uuid);
            // The least significant 16 bits are the whole counter: the 48 bits before it stay zero.
            assertThat(uuid.substring(24)).isEqualTo(String.format("%012x", counter));
            counters.add(counter);
        }
        assertThat(counters).isSorted().doesNotHaveDuplicates();
        assertThat(uuids).isSorted();
    }

    @Test
    @DisplayName("Should keep 100 UUIDv8 ids from one frozen millisecond lexicographically sorted and unique")
    void shouldSortUuidV8LexicographicallyWithinOneMillisecond() {
        CryptoService fixedClockService = new CryptoService(
                Clock.fixed(Instant.ofEpochMilli(FIXED_CLOCK_MILLIS), ZoneOffset.UTC));

        List<String> uuids = fixedClockService.generateUuids(100, false, "V8").uuids();
        assertThat(uuids).hasSize(100).doesNotHaveDuplicates().isSorted();
        assertThat(uuids).allSatisfy(uuid -> {
            assertThat(uuid).matches(UUID_V8_PATTERN);
            assertThat(uuid.charAt(14)).isEqualTo('8');
        });
        List<Long> counters = uuids.stream().map(CryptoServiceTest::counterLow16).toList();
        assertThat(counters).isSorted().doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("Should take the caller-supplied UUIDv8 counter modulo 65536 without touching the shared counter")
    void shouldMaskUuidV8CounterModulo65536() {
        CryptoService fixedClockService = new CryptoService(
                Clock.fixed(Instant.ofEpochMilli(FIXED_CLOCK_MILLIS), ZoneOffset.UTC));

        String masked = fixedClockService.generateUuidV8(0x1_0001L).toString();
        String direct = fixedClockService.generateUuidV8(0x0001L).toString();
        assertThat(masked).isEqualTo(direct);
        assertThat(masked).matches(UUID_V8_PATTERN);
        assertThat(counterLow16(masked)).isEqualTo(0x0001L);

        String saturated = fixedClockService.generateUuidV8(-1L).toString();
        assertThat(saturated).matches(UUID_V8_PATTERN).endsWith("ffff");
        assertThat(counterLow16(saturated)).isEqualTo(0xFFFFL);

        // The explicit-counter overload is pure: the batch mint still starts at sequence 0.
        List<String> batch = fixedClockService.generateUuids(2, false, "V8").uuids();
        assertThat(counterLow16(batch.getFirst())).isZero();
        assertThat(counterLow16(batch.get(1))).isEqualTo(0x0001L);
    }

    @Test
    @DisplayName("Should accept the V8 version case-insensitively and keep V4/V7 unchanged")
    void shouldAcceptUuidV8VersionCaseInsensitively() {
        for (String version : List.of("V8", "v8", " V8 ", "v8\t")) {
            UuidResponse response = cryptoService.generateUuids(1, false, version);
            assertThat(response.version()).isEqualTo("V8");
            assertThat(response.uuids().getFirst()).matches(UUID_V8_PATTERN);
        }
        for (String version : List.of("V4", "v4", " V4")) {
            assertThat(cryptoService.generateUuids(1, false, version).version()).isEqualTo("V4");
        }
        for (String version : List.of("V7", "v7", " V7 ")) {
            assertThat(cryptoService.generateUuids(1, false, version).version()).isEqualTo("V7");
        }

        String compact = cryptoService.generateUuids(1, true, "v8").uuids().getFirst();
        assertThat(compact).matches("^[0-9a-f]{32}$");
        assertThat(compact.charAt(12)).isEqualTo('8');
    }

    @Test
    @DisplayName("Should generate duplicate-free UUIDv8 values across threads without clock flake")
    void shouldGenerateDuplicateFreeUuidV8UnderConcurrency() throws Exception {
        CryptoService fixedClockService = new CryptoService(
                Clock.fixed(Instant.ofEpochMilli(FIXED_CLOCK_MILLIS), ZoneOffset.UTC));

        int threads = 8;
        int mintsPerThread = 10000;
        Set<String> collected = ConcurrentHashMap.newKeySet();
        List<List<String>> perThread = new ArrayList<>(threads);
        for (int i = 0; i < threads; i++) {
            perThread.add(new ArrayList<>(mintsPerThread));
        }

        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int t = 0; t < threads; t++) {
                List<String> sink = perThread.get(t);
                pool.execute(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < mintsPerThread; i++) {
                            String id = fixedClockService.generateUuidV8().toString();
                            collected.add(id);
                            sink.add(id);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertThat(done.await(60, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(collected).hasSize(threads * mintsPerThread);
        for (List<String> list : perThread) {
            assertThat(list).hasSize(mintsPerThread);
            for (int i = 1; i < list.size(); i++) {
                String previous = list.get(i - 1);
                String current = list.get(i);
                assertThat(current)
                        .as("uuidv8 must stay strictly ascending for %s -> %s", previous, current)
                        .isGreaterThan(previous);
            }
        }
        assertThat(collected).allSatisfy(uuid -> assertThat(uuid).matches(UUID_V8_PATTERN));
    }

    @Test
    @DisplayName("Should parse the UUID version case-insensitively and reject unknown versions")
    void shouldParseUuidVersionCaseInsensitively() {
        for (String version : List.of("V7", "v7", " V7 ", "v7\t")) {
            UuidResponse response = cryptoService.generateUuids(1, false, version);
            assertThat(response.version()).isEqualTo("V7");
            assertThat(response.uuids().getFirst()).matches(
                    "^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$");
        }
        for (String version : List.of("V4", "v4", " V4")) {
            UuidResponse response = cryptoService.generateUuids(1, false, version);
            assertThat(response.version()).isEqualTo("V4");
            assertThat(response.uuids().getFirst()).matches(
                    "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");
        }
        for (String version : List.of("V9", "")) {
            assertThatThrownBy(() -> cryptoService.generateUuids(1, false, version))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Invalid version:")
                    .hasMessageContaining("Expected V1, V4, V6, V7 or V8.");
        }
    }

    @Test
    @DisplayName("Should generate UUIDv7 in compact 32-hex format")
    void shouldGenerateUuidV7InCompactFormat() {
        List<String> uuids = cryptoService.generateUuids(3, true, "V7").uuids();
        assertThat(uuids).hasSize(3);
        for (String uuid : uuids) {
            assertThat(uuid).matches("^[0-9a-f]{32}$");
            assertThat(uuid.charAt(12)).isEqualTo('7');
        }
    }

    @Test
    @DisplayName("Should mint inspectable RFC 4122 UUIDv1 and RFC 9562 UUIDv6 values under a fixed clock")
    void shouldInspectUuidV1AndV6RoundTrip() {
        CryptoService fixedClockService = new CryptoService(
                Clock.fixed(Instant.ofEpochMilli(FIXED_CLOCK_MILLIS), ZoneOffset.UTC));

        for (String version : List.of("V1", "v1", " V1 ", "V6", "v6", " V6\t")) {
            String expected = version.trim().toUpperCase(java.util.Locale.ROOT).startsWith("V1")
                    ? "V1"
                    : "V6";
            UuidResponse response = fixedClockService.generateUuids(3, false, version);
            assertThat(response.version()).isEqualTo(expected);
            assertThat(response.uuids()).hasSize(3).doesNotHaveDuplicates();
            for (String uuid : response.uuids()) {
                assertThat(uuid).matches("V1".equals(expected) ? UUID_V1_PATTERN : UUID_V6_PATTERN);
                assertThat(uuid.charAt(14)).isEqualTo("V1".equals(expected) ? '1' : '6');
                assertThat("89ab").contains(String.valueOf(uuid.charAt(19)));
                UuidInspectResponse inspect = fixedClockService.inspectUuid(uuid);
                assertThat(inspect.version()).isEqualTo("V1".equals(expected) ? 1 : 6);
                assertThat(inspect.variant()).isEqualTo("RFC_4122");
                assertThat(inspect.unixTimestampMillis()).isEqualTo(FIXED_CLOCK_MILLIS);
                assertThat(inspect.canonical()).isEqualTo(uuid);
            }
        }
    }

    @Test
    @DisplayName("Should return 32-hex UUIDv6 values that stay unique and ascending inside one frozen millisecond")
    void shouldGenerateUuidV6StrictlyAscendingWithinOneTick() {
        CryptoService fixedClockService = new CryptoService(
                Clock.fixed(Instant.ofEpochMilli(FIXED_CLOCK_MILLIS), ZoneOffset.UTC));

        UuidResponse compactResponse = fixedClockService.generateUuids(1, true, "v6");
        assertThat(compactResponse.version()).isEqualTo("V6");
        String compact = compactResponse.uuids().getFirst();
        assertThat(compact).matches("^[0-9a-f]{32}$");
        assertThat(compact.charAt(12)).isEqualTo('6');
        assertThat("89ab").contains(String.valueOf(compact.charAt(16)));
        assertThat(fixedClockService.inspectUuid(compact).unixTimestampMillis()).isEqualTo(FIXED_CLOCK_MILLIS);

        List<String> canonicalV6 = fixedClockService.generateUuids(100, false, "V6").uuids();
        assertThat(canonicalV6).hasSize(100).doesNotHaveDuplicates().isSorted();
        for (String uuid : canonicalV6) {
            assertThat(uuid).matches(UUID_V6_PATTERN);
            assertThat(fixedClockService.inspectUuid(uuid).unixTimestampMillis()).isEqualTo(FIXED_CLOCK_MILLIS);
        }

        List<String> canonicalV1 = fixedClockService.generateUuids(100, false, "V1").uuids();
        assertThat(canonicalV1).hasSize(100).doesNotHaveDuplicates();
        for (String uuid : canonicalV1) {
            assertThat(uuid).matches(UUID_V1_PATTERN);
            assertThat(fixedClockService.inspectUuid(uuid).unixTimestampMillis()).isEqualTo(FIXED_CLOCK_MILLIS);
        }
    }

    @Test
    @DisplayName("Should draw one random multicast-bit node per service instead of the host MAC address")
    void shouldGenerateUuidV1WithRandomMulticastNode() {
        CryptoService first = new CryptoService(
                Clock.fixed(Instant.ofEpochMilli(FIXED_CLOCK_MILLIS), ZoneOffset.UTC));
        CryptoService second = new CryptoService(
                Clock.fixed(Instant.ofEpochMilli(FIXED_CLOCK_MILLIS), ZoneOffset.UTC));

        long firstNode = nodeBits(first.generateUuidV1().toString());
        assertThat(nodeBits(first.generateUuidV6().toString())).isEqualTo(firstNode);
        assertThat(firstNode & UUID_MULTICAST_BIT).as("multicast bit must be set").isNotZero();
        assertThat(nodeBits(second.generateUuidV1().toString()))
                .as("each service must draw its own node")
                .isNotEqualTo(firstNode);
    }

    @Test
    @DisplayName("Should never emit duplicate UUIDv1 or UUIDv6 values under concurrent generation")
    void shouldNeverEmitDuplicateUuidV1OrV6UnderConcurrency() throws Exception {
        CryptoService fixedClockService = new CryptoService(
                Clock.fixed(Instant.ofEpochMilli(FIXED_CLOCK_MILLIS), ZoneOffset.UTC));

        int threads = 8;
        int mintsPerThread = 2000;
        Set<String> collected = ConcurrentHashMap.newKeySet();
        List<List<String>> perThread = new ArrayList<>(threads);
        for (int i = 0; i < threads; i++) {
            perThread.add(new ArrayList<>(mintsPerThread));
        }

        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int t = 0; t < threads; t++) {
                List<String> sink = perThread.get(t);
                pool.execute(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < mintsPerThread; i++) {
                            String id = (i % 2 == 0 ? fixedClockService.generateUuidV1()
                                    : fixedClockService.generateUuidV6()).toString();
                            collected.add(id);
                            sink.add(id);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertThat(done.await(60, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(collected).hasSize(threads * mintsPerThread);
        for (List<String> list : perThread) {
            assertThat(list).hasSize(mintsPerThread);
            for (int i = 1; i < list.size(); i++) {
                String previous = list.get(i - 1);
                String current = list.get(i);
                assertThat(timeBasedTicks(current))
                        .as("time-based ticks must not regress for %s -> %s", previous, current)
                        .isGreaterThanOrEqualTo(timeBasedTicks(previous));
                assertThat(current).isNotEqualTo(previous);
            }
        }
        assertThat(collected).allSatisfy(uuid -> {
            char versionNibble = uuid.charAt(14);
            assertThat(versionNibble).isIn('1', '6');
            assertThat("89ab").contains(String.valueOf(uuid.charAt(19)));
        });
    }

    @Test
    @DisplayName("Should clamp a backwards clock and bump the clock sequence instead of colliding")
    void shouldNotRegressUuidV1OrV6WhenClockGoesBackwards() {
        MutableClock mutableClock = new MutableClock(Instant.ofEpochMilli(FIXED_CLOCK_MILLIS));
        CryptoService service = new CryptoService(mutableClock);

        String v1First = service.generateUuidV1().toString();
        mutableClock.set(Instant.ofEpochMilli(FIXED_CLOCK_MILLIS - 60_000L));
        String v6AfterRegression = service.generateUuidV6().toString();
        String v1AfterRegression = service.generateUuidV1().toString();

        long firstMillis = service.inspectUuid(v1First).unixTimestampMillis();
        assertThat(service.inspectUuid(v6AfterRegression).unixTimestampMillis())
                .as("v6 must not regress below the last emitted timestamp")
                .isGreaterThanOrEqualTo(firstMillis);
        assertThat(service.inspectUuid(v1AfterRegression).unixTimestampMillis())
                .isEqualTo(service.inspectUuid(v6AfterRegression).unixTimestampMillis());
        assertThat(List.of(v1First, v6AfterRegression, v1AfterRegression)).doesNotHaveDuplicates();
        assertThat(v6AfterRegression).matches(UUID_V6_PATTERN);
        assertThat(v1AfterRegression).matches(UUID_V1_PATTERN);
    }

    @Test
    @DisplayName("Should exhaust the 14-bit clock sequence and then advance one 100-ns tick on wrap")
    void shouldWrapUuidClockSequenceByAdvancingOneTick() {
        CryptoService fixedClockService = new CryptoService(
                Clock.fixed(Instant.ofEpochMilli(FIXED_CLOCK_MILLIS), ZoneOffset.UTC));

        // The service seeds the 14-bit clock sequence at a random value, so where the wrap lands
        // within a fixed tick is unknown; what is always true is that one tick holds at most 0x4000
        // distinct sequences, every wrap consumes exactly one 100-ns tick, and ticks never regress.
        long firstTicks = timeBasedTicks(fixedClockService.generateUuidV1().toString());
        long previousTicks = firstTicks;
        int tickTransitions = 0;
        for (int i = 0; i < 0x4000; i++) {
            long currentTicks = timeBasedTicks(fixedClockService.generateUuidV1().toString());
            assertThat(currentTicks)
                    .as("time-based ticks must never regress")
                    .isGreaterThanOrEqualTo(previousTicks);
            if (currentTicks > previousTicks) {
                assertThat(currentTicks)
                        .as("a sequence wrap must consume exactly one 100-ns tick")
                        .isEqualTo(previousTicks + 1);
                tickTransitions++;
            }
            previousTicks = currentTicks;
        }
        assertThat(tickTransitions)
                .as("0x4000 fixed-tick mints must exhaust the 14-bit sequence and wrap exactly once")
                .isEqualTo(1);
        assertThat(previousTicks).isEqualTo(firstTicks + 1);

        long wrappedTicks = timeBasedTicks(fixedClockService.generateUuidV6().toString());
        assertThat(wrappedTicks).isGreaterThanOrEqualTo(firstTicks);
        assertThat(fixedClockService.inspectUuid(fixedClockService.generateUuidV6().toString())
                .unixTimestampMillis()).isEqualTo(FIXED_CLOCK_MILLIS);
    }

    @Test
    @DisplayName("Should reject unknown UUID versions naming V1, V4, V6, V7 and V8")
    void shouldRejectUnknownVersionNamingV1V4V6V7V8() {
        for (String version : List.of("V9", "", "V2", "1")) {
            assertThatThrownBy(() -> cryptoService.generateUuids(1, false, version))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Expected V1, V4, V6, V7 or V8.");
        }
        for (String version : List.of("V1", "V4", "V6", "V7", "V8")) {
            assertThat(cryptoService.generateUuids(1, false, version).version()).isEqualTo(version);
        }
    }

    private static long timeBasedTicks(String uuid) {
        java.util.UUID parsed = java.util.UUID.fromString(uuid);
        long most = parsed.getMostSignificantBits();
        if (parsed.version() == 1) {
            // RFC 4122 v1 MSB: time_low[63:32] | time_mid[31:16] | version[15:12] | time_hi[11:0]
            long timeLow = most >>> 32;                       // 32 bits
            long timeMid = (most >>> 16) & 0xFFFFL;           // 16 bits
            long timeHi = most & 0x0FFFL;                     // 12 bits
            return (timeHi << 48) | (timeMid << 32) | timeLow;
        }
        // RFC 9562 v6 MSB: top32=bits[63:32], mid16=bits[31:16], version[15:12], low12=bits[11:0]
        long top = most >>> 32;                                // 32 bits (tick bits 28..59)
        long mid = (most >>> 16) & 0xFFFFL;                    // 16 bits (tick bits 12..27)
        long low = most & 0x0FFFL;                              // 12 bits (tick bits 0..11)
        return (top << 28) | (mid << 12) | low;
    }

    private static long nodeBits(String uuid) {
        return java.util.UUID.fromString(uuid).getLeastSignificantBits() & 0xFFFF_FFFF_FFFFL;
    }

    private static long timestampMillis(String uuid) {
        return Long.parseLong(uuid.substring(0, 8) + uuid.substring(9, 13), 16);
    }

    private static long counterLow16(String uuid) {
        return Long.parseLong(uuid.substring(32), 16);
    }

    private static long sequence(String uuid) {
        long randA = Long.parseLong(uuid.substring(15, 18), 16);
        long counterHighNibbleBits = (Character.digit(uuid.charAt(19), 16) & 0x03) << 2;
        long counterLowNibbleBits = (Character.digit(uuid.charAt(20), 16) >> 2) & 0x03;
        return (randA << 4) | counterHighNibbleBits | counterLowNibbleBits;
    }

    private static final class MutableClock extends Clock {

        private volatile Instant instant;

        private MutableClock(Instant instant) {
            this.instant = instant;
        }

        private void set(Instant newInstant) {
            this.instant = newInstant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }

    @Test
    @DisplayName("base32 - should encode UTF-8 bytes to canonical uppercase padded RFC 4648 output")
    void shouldEncodeBase32() {
        assertThat(cryptoService.base32(new Base32Request("ENCODE", "foobar")).result())
                .isEqualTo("MZXW6YTBOI======");
        assertThat(cryptoService.base32(new Base32Request("encode", "Hello World")).result())
                .isEqualTo("JBSWY3DPEBLW64TMMQ======");
        assertThat(cryptoService.base32(new Base32Request("ENCODE", "a")).result())
                .isEqualTo("ME======");
        assertThat(cryptoService.base32(new Base32Request("ENCODE", "\u00e9")).result())
                .isEqualTo("YOUQ====");
    }

    @Test
    @DisplayName("base32 - should decode padded, unpadded and lowercase input")
    void shouldDecodeBase32Tolerantly() {
        assertThat(cryptoService.base32(new Base32Request("DECODE", "MZXW6YTBOI======")))
                .isEqualTo(new Base32Response("DECODE", "foobar"));
        assertThat(cryptoService.base32(new Base32Request("DECODE", "MZXW6YTBOI")).result())
                .isEqualTo("foobar");
        assertThat(cryptoService.base32(new Base32Request("DECODE", "mzxw6ytboi")).result())
                .isEqualTo("foobar");
        assertThat(cryptoService.base32(new Base32Request("DECODE", "JBSWY3DPEBLW64TMMQ======")).result())
                .isEqualTo("Hello World");
    }

    @Test
    @DisplayName("base32 - should round-trip arbitrary UTF-8 text")
    void shouldRoundTripBase32() {
        for (String sample : List.of("f", "fo", "foo", "foob", "fooba", "foobar", "Gr\u00fc\u00dfe \u2603")) {
            String encoded = cryptoService.base32(new Base32Request("ENCODE", sample)).result();
            assertThat(encoded).matches("^[A-Z2-7]*=*$");
            assertThat(encoded.length() % 8).isZero();
            assertThat(cryptoService.base32(new Base32Request("DECODE", encoded)).result()).isEqualTo(sample);
        }
    }

    @Test
    @DisplayName("base32 - should reject invalid characters, impossible lengths and non-zero trailing bits")
    void shouldRejectInvalidBase32() {
        assertThatThrownBy(() -> cryptoService.base32(new Base32Request("DECODE", "MZXW6YTBOI=====!")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unexpected character '!'");
        assertThatThrownBy(() -> cryptoService.base32(new Base32Request("DECODE", "MZXW6YTBO0")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unexpected character '0'");
        assertThatThrownBy(() -> cryptoService.base32(new Base32Request("DECODE", "MZXW6YTBO")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("invalid length");
        assertThatThrownBy(() -> cryptoService.base32(new Base32Request("DECODE", "MZXW6YTBOJ")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("non-zero trailing bits");
        assertThatThrownBy(() -> cryptoService.base32(new Base32Request("DECODE", "MZXW6=YTB")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("misplaced padding");
        assertThatThrownBy(() -> cryptoService.base32(new Base32Request("DECODE", "MZXW6YTBOI==")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("incorrect padding");
    }

    @Test
    @DisplayName("base32 - should reject an unknown action")
    void shouldRejectUnknownBase32Action() {
        assertThatThrownBy(() -> cryptoService.base32(new Base32Request("ROT13", "foobar")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid action");
    }

    @Test
    @DisplayName("base32 - should enforce the 8192-character cap in the service guard")
    void base32ShouldEnforceContentCapInServiceGuard() {
        String atCap = "a".repeat(8192);
        assertThat(cryptoService.base32(new Base32Request("ENCODE", atCap)).result()).isNotEmpty();
        // Exact-cap round-trip is decode-side only: encode output is always longer than the input, so a
        // 8192-character input cannot round-trip back through an 8192-cap decoder. 5120 bytes encode to
        // exactly 8192 Base32 characters (5120 * 8 / 5, no padding), so DECODE of an 8192-character
        // string returns the original.
        String payload = "a".repeat(5120);
        String atCapEncoded = cryptoService.base32(new Base32Request("ENCODE", payload)).result();
        assertThat(atCapEncoded).hasSize(8192);
        assertThat(cryptoService.base32(new Base32Request("DECODE", atCapEncoded)).result())
                .isEqualTo(payload);

        String overCap = "a".repeat(8193);
        assertThatThrownBy(() -> cryptoService.base32(new Base32Request("ENCODE", overCap)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content must be at most 8192 characters");
        assertThatThrownBy(() -> cryptoService.base32(new Base32Request("DECODE", "A".repeat(8193))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content must be at most 8192 characters");
    }
    @Test
    @DisplayName("base58 - should encode and decode the known Bitcoin-alphabet vector")
    void base58ShouldEncodeAndDecodeKnownVector() {
        assertThat(cryptoService.base58(new Base58Request("ENCODE", "Hello World!")).result())
                .isEqualTo("2NEpo7TZRRrLZSi2U");
        assertThat(cryptoService.base58(new Base58Request("encode", "Hello World!")))
                .isEqualTo(new Base58Response("ENCODE", "2NEpo7TZRRrLZSi2U"));
        assertThat(cryptoService.base58(new Base58Request("DECODE", "2NEpo7TZRRrLZSi2U")))
                .isEqualTo(new Base58Response("DECODE", "Hello World!"));
        for (String sample : List.of("f", "fo", "foo", "foobar", "The quick brown fox", "Gr\u00fc\u00dfe \u2603")) {
            String encoded = cryptoService.base58(new Base58Request("ENCODE", sample)).result();
            assertThat(encoded).doesNotContain("0", "O", "I", "l");
            assertThat(cryptoService.base58(new Base58Request("DECODE", encoded)).result()).isEqualTo(sample);
        }
    }

    @Test
    @DisplayName("base58 - should preserve leading zero bytes and round-trip Unicode")
    void base58ShouldPreserveLeadingZeroBytesAndUnicode() {
        String nulPrefixed = "\u0000A";
        String encoded = cryptoService.base58(new Base58Request("ENCODE", nulPrefixed)).result();
        assertThat(encoded).startsWith("1");
        assertThat(encoded).isEqualTo("1" + cryptoService.base58(new Base58Request("ENCODE", "A")).result());
        assertThat(cryptoService.base58(new Base58Request("DECODE", encoded)).result()).isEqualTo(nulPrefixed);

        String threeZeros = "\u0000\u0000\u0000hello";
        String threeEncoded = cryptoService.base58(new Base58Request("ENCODE", threeZeros)).result();
        assertThat(threeEncoded).startsWith("111");
        assertThat(threeEncoded).doesNotStartWith("1111");
        assertThat(cryptoService.base58(new Base58Request("DECODE", threeEncoded)).result()).isEqualTo(threeZeros);

        for (String sample : List.of("Gr\u00fc\u00dfe", "\u65e5\u672c\u8a9e", "\ud83d\ude80 rocket", " caf\u00e9 ")) {
            String roundTrip = cryptoService.base58(new Base58Request("DECODE",
                    cryptoService.base58(new Base58Request("ENCODE", sample)).result())).result();
            assertThat(roundTrip).isEqualTo(sample);
        }
    }

    @Test
    @DisplayName("base58 - should be deterministic across repeated calls")
    void base58ShouldBeDeterministicAcrossRepeatedCalls() {
        String encoded = cryptoService.base58(new Base58Request("ENCODE", "determinism \u2603")).result();
        for (int i = 0; i < 5; i++) {
            assertThat(cryptoService.base58(new Base58Request("ENCODE", "determinism \u2603")).result())
                    .isEqualTo(encoded);
        }
        String decoded = cryptoService.base58(new Base58Request("DECODE", encoded)).result();
        for (int i = 0; i < 5; i++) {
            assertThat(cryptoService.base58(new Base58Request("DECODE", encoded)).result()).isEqualTo(decoded);
        }
    }

    @Test
    @DisplayName("base58 - should reject invalid alphabet characters, invalid UTF-8 and bad actions")
    void base58ShouldRejectInvalidInput() {
        assertThatThrownBy(() -> cryptoService.base58(new Base58Request("DECODE", "0OIl")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("outside the Bitcoin Base58 alphabet");
        assertThatThrownBy(() -> cryptoService.base58(new Base58Request("DECODE", "2NEpo7T+Z")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("outside the Bitcoin Base58 alphabet");
        assertThatThrownBy(() -> cryptoService.base58(new Base58Request("DECODE", "5Q")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not valid UTF-8");
        assertThatThrownBy(() -> cryptoService.base58(new Base58Request("ROT13", "foobar")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ENCODE or DECODE");
        assertThatThrownBy(() -> cryptoService.base58(new Base58Request("ENCODE", "   ")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content must not be blank");
        assertThatThrownBy(() -> cryptoService.base58(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("action must not be blank");
    }

    @Test
    @DisplayName("base58 - should enforce the 8192-character cap in the service guard")
    void base58ShouldEnforceContentCapInServiceGuard() {
        String atCap = "a".repeat(8192);
        // ENCODE grows 8192 bytes to ~11190 Base58 chars, so only the encode side can sit at the cap.
        String atCapEncoded = cryptoService.base58(new Base58Request("ENCODE", atCap)).result();
        assertThat(atCapEncoded).isNotEmpty();
        // 5000 bytes encode to ~6830 Base58 chars, comfortably inside the decode-side cap.
        String decodableAtCap = "a".repeat(5000);
        assertThat(cryptoService.base58(new Base58Request("DECODE",
                cryptoService.base58(new Base58Request("ENCODE", decodableAtCap)).result())).result())
                .isEqualTo(decodableAtCap);

        String overCap = "a".repeat(8193);
        assertThatThrownBy(() -> cryptoService.base58(new Base58Request("ENCODE", overCap)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at most 8192 characters");
        assertThatThrownBy(() -> cryptoService.base58(new Base58Request("DECODE", "1".repeat(8193))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at most 8192 characters");
    }

    // --- RFC 1924 Base85 (UTILTOOLS-203) ------------------------------------------------------

    private static final String BASE85_ALPHABET =
            "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz!#$%&()*+-;<=>?@^_`{|}~";

    /**
     * Independent reference decoder written straight from the contract with {@link BigInteger}: pad the
     * final partial group with {@code 'u'} (alphabet index 56), round to the nearest multiple of
     * {@code 256^r} (ties up), mask to 32 bits and keep the group's leading bytes. Using unbounded
     * arithmetic here means a {@code long}/{@code int} narrowing slip in the service cannot hide.
     */
    private static byte[] referenceBase85Bytes(String content) {
        byte[] bytes = new byte[(content.length() / 5) * 4
                + (content.length() % 5 == 0 ? 0 : (content.length() % 5) - 1)];
        int written = 0;
        BigInteger radix = BigInteger.valueOf(85);
        BigInteger mask32 = BigInteger.valueOf(0xFFFF_FFFFL);
        for (int offset = 0; offset < content.length(); offset += 5) {
            int digits = Math.min(5, content.length() - offset);
            BigInteger value = BigInteger.ZERO;
            for (int i = 0; i < 5; i++) {
                int digit = i < digits ? BASE85_ALPHABET.indexOf(content.charAt(offset + i)) : 56;
                value = value.multiply(radix).add(BigInteger.valueOf(digit));
            }
            int dropped = 5 - digits;
            if (dropped > 0) {
                BigInteger unit = BigInteger.ONE.shiftLeft(8 * dropped);
                value = value.add(unit.shiftRight(1)).divide(unit).multiply(unit);
            }
            value = value.and(mask32);
            for (int i = 0; i < digits - 1; i++) {
                bytes[written++] = value.shiftRight(8 * (3 - i)).byteValue();
            }
        }
        return bytes;
    }

    /**
     * Independent reference encoder written straight from the contract: UTF-8 bytes in 4-byte big-endian groups,
     * a final partial group zero-padded on the right, {@code ceil(5*n/4)} alphabet characters out. Uses
     * {@link BigInteger} so it cannot inherit a shift/narrowing mistake from the service.
     */
    private static String referenceBase85Encode(byte[] payload) {
        BigInteger radix = BigInteger.valueOf(85);
        StringBuilder encoded = new StringBuilder();
        for (int offset = 0; offset < payload.length; offset += 4) {
            int count = Math.min(4, payload.length - offset);
            long group = 0;
            for (int i = 0; i < 4; i++) {
                group = (group << 8) | (i < count ? payload[offset + i] & 0xFF : 0);
            }
            char[] digits = new char[5];
            for (int i = 4; i >= 0; i--) {
                digits[i] = BASE85_ALPHABET.charAt((int) (group % 85));
                group /= 85;
            }
            encoded.append(digits, 0, count == 4 ? 5 : count + 1);
        }
        return encoded.toString();
    }

    /** Asserts the service agrees with the reference decoder, including its strict UTF-8 rejection. */
    private void assertBase85MatchesReference(String encoded) {
        byte[] expected = referenceBase85Bytes(encoded);
        String decodedText;
        try {
            decodedText = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(expected))
                    .toString();
        } catch (CharacterCodingException e) {
            assertThatThrownBy(() -> cryptoService.base85(new Base85Request("DECODE", encoded)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("not valid UTF-8");
            return;
        }
        assertThat(cryptoService.base85(new Base85Request("DECODE", encoded)).result())
                .as("decode of %s (expected bytes %s)", encoded,
                        java.util.HexFormat.of().formatHex(expected))
                .isEqualTo(decodedText);
    }

    @Test
    @DisplayName("base85 - should encode and decode the known RFC 1924 vectors")
    void base85ShouldEncodeAndDecodeKnownVector() {
        assertThat(cryptoService.base85(new Base85Request("ENCODE", "Hello")).result()).isEqualTo("NM&qnZv");
        assertThat(cryptoService.base85(new Base85Request("encode", "Hello")))
                .isEqualTo(new Base85Response("ENCODE", "NM&qnZv"));
        assertThat(cryptoService.base85(new Base85Request("ENCODE", "Hello World!")).result())
                .isEqualTo("NM&qnZy;B1a%^NF");
        assertThat(cryptoService.base85(new Base85Request("DECODE", "NM&qnZy;B1a%^NF")))
                .isEqualTo(new Base85Response("DECODE", "Hello World!"));
        // Four whole groups (16 ASCII bytes) emit exactly 20 characters: 5 * 16 / 4.
        String sixteen = "abcdefghijklmnop";
        String sixteenEncoded = cryptoService.base85(new Base85Request("ENCODE", sixteen)).result();
        assertThat(sixteenEncoded).hasSize(20);
        assertThat(cryptoService.base85(new Base85Request("DECODE", sixteenEncoded)).result()).isEqualTo(sixteen);
    }

    @Test
    @DisplayName("base85 - should emit ceil(5n/4) characters and round-trip empty and every partial group")
    void base85ShouldRoundTripEveryPartialGroupLength() {
        assertThat(cryptoService.base85(new Base85Request("ENCODE", "")).result()).isEmpty();
        assertThat(cryptoService.base85(new Base85Request("DECODE", "")).result()).isEmpty();

        String[] samples = {
                "a", "ab", "abc", "abcd", "abcde", "abcdef", "abcdefg", "f", "fo", "foo", "foobar",
                "Hello", "Hello World!", "The quick brown fox jumps over the lazy dog"};
        for (String sample : samples) {
            String encoded = cryptoService.base85(new Base85Request("ENCODE", sample)).result();
            int bytes = sample.getBytes(StandardCharsets.UTF_8).length;
            assertThat(encoded).as("encoded length of %s", sample).hasSize((5 * bytes + 3) / 4);
            assertThat(cryptoService.base85(new Base85Request("DECODE", encoded)).result()).isEqualTo(sample);
            assertBase85MatchesReference(encoded);
        }

        // Unicode round-trip: multibyte sequences survive the byte-oriented codec unchanged.
        for (String sample : List.of("Gr\u00fc\u00dfe", "\u65e5\u672c\u8a9e", "\ud83d\ude80 rocket",
                " caf\u00e9 ", "\u00e9", "\u00e9\u00e9\u00e9")) {
            String encoded = cryptoService.base85(new Base85Request("ENCODE", sample)).result();
            assertThat(cryptoService.base85(new Base85Request("DECODE", encoded)).result()).isEqualTo(sample);
        }
    }

    @Test
    @DisplayName("base85 - should be deterministic across repeated calls")
    void base85ShouldBeDeterministicAcrossRepeatedCalls() {
        String encoded = cryptoService.base85(new Base85Request("ENCODE", "determinism \u2603")).result();
        for (int i = 0; i < 5; i++) {
            assertThat(cryptoService.base85(new Base85Request("ENCODE", "determinism \u2603")).result())
                    .isEqualTo(encoded);
        }
        String decoded = cryptoService.base85(new Base85Request("DECODE", encoded)).result();
        for (int i = 0; i < 5; i++) {
            assertThat(cryptoService.base85(new Base85Request("DECODE", encoded)).result()).isEqualTo(decoded);
        }
    }

    @Test
    @DisplayName("base85 - should match the reference decoder across every partial-group residue class")
    void base85ShouldMatchReferenceDecoderOnAllResidues() {
        // Exhaustive over the final two digits of each residue class, plus non-canonical groups above 2^32
        // which must stay total and deterministic (no long -> int overflow, no exception from the masking).
        for (String prefix : List.of("000", "40", "}0", "~~")) {
            for (int first = 0; first < 85; first++) {
                for (int second = 0; second < 85; second++) {
                    String tail = "" + BASE85_ALPHABET.charAt(first) + BASE85_ALPHABET.charAt(second);
                    String group = prefix + tail;
                    if (group.length() > 5) {
                        group = group.substring(0, 5);
                    }
                    assertBase85MatchesReference(group);
                    for (int digits = 2; digits < group.length(); digits++) {
                        assertBase85MatchesReference(group.substring(0, digits));
                    }
                }
            }
        }
        // A full group whose value exceeds 2^32 (4,337,145,187) is masked, not truncated by an int cast.
        assertThat(cryptoService.base85(new Base85Request("DECODE", "}0000")).result())
                .isEqualTo("\u0002?\u0005c");
        // Round-to-nearest is exactly inverted for real payloads: a strided sweep of 3- and 4-byte payloads must
        // survive encode -> decode unchanged, and agree with the unbounded reference on the encoded form. The
        // exhaustive 1- and 2-byte space is pinned separately by base85ShouldRoundTripExhaustivePartialGroups.
        for (int first = 33; first < 127; first += 7) {
            for (int second = 33; second < 127; second += 11) {
                for (int third = 33; third < 127; third += 13) {
                    String three = "" + (char) first + (char) second + (char) third;
                    String threeEncoded = cryptoService.base85(new Base85Request("ENCODE", three)).result();
                    assertThat(cryptoService.base85(new Base85Request("DECODE", threeEncoded)).result())
                            .isEqualTo(three);
                    assertBase85MatchesReference(threeEncoded);
                    String four = three + (char) third;
                    String fourEncoded = cryptoService.base85(new Base85Request("ENCODE", four)).result();
                    assertThat(cryptoService.base85(new Base85Request("DECODE", fourEncoded)).result())
                            .isEqualTo(four);
                }
            }
        }
        // "~~~~~" folds to 0x0878_0EC4, which is not well-formed UTF-8: the strict gate rejects it (400),
        // it never reaches a narrowing conversion and never surfaces as a 500.
        assertThatThrownBy(() -> cryptoService.base85(new Base85Request("DECODE", "~~~~~")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not valid UTF-8");
    }

    @Test
    @DisplayName("base85 - should round-trip every non-blank 1- and 2-byte ASCII payload (16,510 exhaustive vectors)")
    void base85ShouldRoundTripExhaustivePartialGroups() {
        // The 'u'-padding residual has either sign (e in (pad - 85^r, pad]), so the residues a truncating decoder
        // loses are the ones with e < 0. This sweep is exhaustive over both partial-group spaces that matter:
        // 127 one-byte payloads (0x01..0x7F) plus 16,383 two-byte payloads (every 0x00..0x7F pair except the
        // all-NUL one) = 16,510 generated vectors, with no hand-picked selection. ASCII 0-32 therefore appears in
        // the first byte position and both signs of e occur inside the space.
        int vectors = 0;
        for (int first = 1; first < 128; first++) {
            vectors += assertBase85PartialGroupRoundTrip(String.valueOf((char) first), 2);
        }
        for (int first = 0; first < 128; first++) {
            for (int second = 0; second < 128; second++) {
                if (first == 0 && second == 0) {
                    // The single all-NUL payload is the only case DOD-11 excludes ("non-blank").
                    continue;
                }
                vectors += assertBase85PartialGroupRoundTrip("" + (char) first + (char) second, 3);
            }
        }
        assertThat(vectors).as("DOD-11 generated vector count").isEqualTo(16_510);

        // Non-canonical group: "~~~~~" accumulates 4,437,053,124, is masked to 0x0878_0EC4 (142,085,828) -- the
        // value verified by the probe-falsification; plan DOD-11's 0x08 0x78 0x1C 0x04 is a transposition, do not
        // "fix" the codec to it. Those bytes are not well-formed UTF-8, so the strict gate rejects them: no
        // narrowing overflow, no exception type outside IllegalArgumentException, no 500.
        assertThatThrownBy(() -> cryptoService.base85(new Base85Request("DECODE", "~~~~~")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not valid UTF-8");
    }

    /**
     * Round-trips one partial-group payload and returns 1 so call sites can count generated vectors.
     *
     * <p>Whitespace-only content (ASCII 0x09-0x0D, 0x1C-0x1F, 0x20) is the one part of the space the service's
     * {@code ENCODE} guard refuses -- {@code content.isBlank()} mirrors the DTO's {@code @NotBlank}, so such
     * payloads are unreachable over HTTP. For those the round-trip is pinned through the reference encoder plus
     * the real decoder, and the guard itself is asserted to be the only thing that stops them; every other
     * payload goes through the real encoder and the real decoder.
     */
    private int assertBase85PartialGroupRoundTrip(String payload, int expectedLength) {
        String referenceEncoded = referenceBase85Encode(payload.getBytes(StandardCharsets.UTF_8));
        assertThat(referenceEncoded).as("reference encoded length of %s", describeBase85Payload(payload))
                .hasSize(expectedLength);
        assertThat(cryptoService.base85(new Base85Request("DECODE", referenceEncoded)).result())
                .as("decode(encode(%s))", describeBase85Payload(payload))
                .isEqualTo(payload);
        assertBase85MatchesReference(referenceEncoded);
        if (payload.isBlank()) {
            assertThatThrownBy(() -> cryptoService.base85(new Base85Request("ENCODE", payload)))
                    .as("blank guard for %s", describeBase85Payload(payload))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("content must not be blank");
            return 1;
        }
        String encoded = cryptoService.base85(new Base85Request("ENCODE", payload)).result();
        assertThat(encoded).as("service vs reference encoding of %s", describeBase85Payload(payload))
                .isEqualTo(referenceEncoded);
        assertThat(cryptoService.base85(new Base85Request("DECODE", encoded)).result())
                .as("service round-trip of %s", describeBase85Payload(payload))
                .isEqualTo(payload);
        return 1;
    }

    private static String describeBase85Payload(String payload) {
        StringBuilder hex = new StringBuilder();
        for (byte b : payload.getBytes(StandardCharsets.UTF_8)) {
            hex.append(String.format("0x%02X ", b));
        }
        return hex.toString().trim();
    }

    @Test
    @DisplayName("base85 - should reject invalid alphabet characters, bad lengths and bad actions")
    void base85ShouldRejectInvalidInput() {
        assertThatThrownBy(() -> cryptoService.base85(new Base85Request("DECODE", "NM&q ")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("outside the RFC 1924 Base85 alphabet");
        assertThatThrownBy(() -> cryptoService.base85(new Base85Request("DECODE", "\"NM&q\"")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("outside the RFC 1924 Base85 alphabet");
        assertThatThrownBy(() -> cryptoService.base85(new Base85Request("DECODE", "NM&q\u00e9")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("outside the RFC 1924 Base85 alphabet");
        assertThatThrownBy(() -> cryptoService.base85(new Base85Request("DECODE", "N")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("final group of 1 character");
        assertThatThrownBy(() -> cryptoService.base85(new Base85Request("ROT13", "foobar")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ENCODE or DECODE");
        assertThatThrownBy(() -> cryptoService.base85(new Base85Request("ENCODE", "   ")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content must not be blank");
        assertThatThrownBy(() -> cryptoService.base85(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("action must not be blank");
    }

    @Test
    @DisplayName("base85 - should enforce the 8192-character cap in the service guard")
    void base85ShouldEnforceContentCapInServiceGuard() {
        String atCap = "a".repeat(8192);
        assertThat(cryptoService.base85(new Base85Request("ENCODE", atCap)).result())
                .hasSize((5 * 8192 + 3) / 4);
        // 6553 bytes encode to exactly 8192 characters: the largest DECODE payload allowed by the cap.
        String decodeAtCap = "a".repeat(6553);
        String atCapEncoded = cryptoService.base85(new Base85Request("ENCODE", decodeAtCap)).result();
        assertThat(atCapEncoded).hasSize(8192);
        assertThat(cryptoService.base85(new Base85Request("DECODE", atCapEncoded)).result()).isEqualTo(decodeAtCap);

        String overCap = "a".repeat(8193);
        assertThatThrownBy(() -> cryptoService.base85(new Base85Request("ENCODE", overCap)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at most 8192 characters");
        assertThatThrownBy(() -> cryptoService.base85(new Base85Request("DECODE", "0".repeat(8193))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at most 8192 characters");
    }

    // --- JWT decode (decode-only) -------------------------------------------------------------

    private static final String JWT_HEADER_SEGMENT = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9";
    private static final String JWT_PAYLOAD_SEGMENT =
            "eyJzdWIiOiIxMjM0NTY3ODkwIiwibmFtZSI6IkpvaG4gRG9lIiwiaWF0IjoxNTE2MjM5MDIyfQ";
    private static final String JWT_SIGNATURE_SEGMENT = "SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c";
    private static final String JWT_KNOWN_TOKEN =
            JWT_HEADER_SEGMENT + "." + JWT_PAYLOAD_SEGMENT + "." + JWT_SIGNATURE_SEGMENT;

    private static String base64Url(String text) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String base64Url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String compact(String header, String payload, String signature) {
        return header + "." + payload + "." + signature;
    }

    @Test
    @DisplayName("jwtDecode - should decode the known HS256 example without claiming verification")
    void shouldDecodeKnownHs256Token() {
        JwtDecodeResponse decoded = cryptoService.jwtDecode(new JwtDecodeRequest(JWT_KNOWN_TOKEN));

        assertThat(decoded.algorithm()).isEqualTo("HS256");
        assertThat(decoded.type()).isEqualTo("JWT");
        assertThat(decoded.header().path("alg").asText()).isEqualTo("HS256");
        assertThat(decoded.header().path("typ").asText()).isEqualTo("JWT");
        assertThat(decoded.payload().path("sub").asText()).isEqualTo("1234567890");
        assertThat(decoded.payload().path("name").asText()).isEqualTo("John Doe");
        assertThat(decoded.payload().path("iat").asInt()).isEqualTo(1516239022);
        assertThat(decoded.signaturePresent()).isTrue();
        assertThat(decoded.signatureBytes()).isEqualTo(32);
        assertThat(decoded.verified()).isFalse();
    }

    @Test
    @DisplayName("jwtDecode - should accept unpadded base64url segments")
    void shouldDecodeUnpaddedSegments() {
        String header = base64Url("{\"alg\":\"HS512\",\"kid\":\"k1\"}");
        String payload = base64Url("{\"sub\":\"42\"}");
        String signature = base64Url(new byte[] {1, 2, 3});

        JwtDecodeResponse decoded = cryptoService.jwtDecode(
                new JwtDecodeRequest(compact(header, payload, signature)));

        assertThat(header).doesNotContain("=");
        assertThat(payload).doesNotContain("=");
        assertThat(signature).doesNotContain("=");
        assertThat(decoded.algorithm()).isEqualTo("HS512");
        assertThat(decoded.type()).isNull();
        assertThat(decoded.payload().path("sub").asText()).isEqualTo("42");
        assertThat(decoded.signaturePresent()).isTrue();
        assertThat(decoded.signatureBytes()).isEqualTo(3);
        assertThat(decoded.verified()).isFalse();
    }

    @Test
    @DisplayName("jwtDecode - should report an empty signature segment as absent with zero bytes")
    void shouldReportEmptySignatureAsAbsent() {
        JwtDecodeResponse decoded = cryptoService.jwtDecode(new JwtDecodeRequest(
                compact(base64Url("{\"alg\":\"none\"}"), base64Url("{\"sub\":\"1\"}"), "")));

        assertThat(decoded.algorithm()).isEqualTo("none");
        assertThat(decoded.signaturePresent()).isFalse();
        assertThat(decoded.signatureBytes()).isZero();
        assertThat(decoded.verified()).isFalse();
    }

    @Test
    @DisplayName("jwtDecode - should reject malformed compact tokens with a BAD_REQUEST-worthy message")
    void shouldRejectMalformedCompactTokens() {
        String header = base64Url("{\"alg\":\"HS256\",\"typ\":\"JWT\"}");
        String payload = base64Url("{\"sub\":\"1\"}");
        String signature = base64Url(new byte[] {9, 9, 9});
        String paddedHeader = Base64.getUrlEncoder().encodeToString("{\"alg\":\"HS256X\"}"
                .getBytes(StandardCharsets.UTF_8));
        String paddedPayload = Base64.getUrlEncoder().encodeToString("{\"sub\":\"1\"}"
                .getBytes(StandardCharsets.UTF_8));
        String paddedSignature = Base64.getUrlEncoder().encodeToString(new byte[] {1, 2});
        String invalidUtf8 = base64Url(new byte[] {(byte) 0xC3, (byte) 0x28});

        assertThatThrownBy(() -> cryptoService.jwtDecode(new JwtDecodeRequest(null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("token is required");
        assertThatThrownBy(() -> cryptoService.jwtDecode(new JwtDecodeRequest("   ")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("token is required");
        assertThatThrownBy(() -> cryptoService.jwtDecode(new JwtDecodeRequest("a".repeat(16385))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not exceed 16384 characters");
        assertThatThrownBy(() -> cryptoService.jwtDecode(new JwtDecodeRequest("two.segments")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exactly three dot-separated segments");
        assertThatThrownBy(() -> cryptoService.jwtDecode(
                new JwtDecodeRequest(header + "." + payload + "." + signature + ".extra")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exactly three dot-separated segments");
        assertThatThrownBy(() -> cryptoService.jwtDecode(
                new JwtDecodeRequest(compact("", payload, signature))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("header segment must not be empty");
        assertThatThrownBy(() -> cryptoService.jwtDecode(
                new JwtDecodeRequest(compact(header, "", signature))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("payload segment must not be empty");
        assertThatThrownBy(() -> cryptoService.jwtDecode(
                new JwtDecodeRequest(compact(paddedHeader, payload, signature))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("header segment must not be base64url padded");
        assertThatThrownBy(() -> cryptoService.jwtDecode(
                new JwtDecodeRequest(compact(header, paddedPayload, signature))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("payload segment must not be base64url padded");
        assertThatThrownBy(() -> cryptoService.jwtDecode(
                new JwtDecodeRequest(compact(header, payload, paddedSignature))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("signature segment must not be base64url padded");
        assertThatThrownBy(() -> cryptoService.jwtDecode(
                new JwtDecodeRequest(compact("abc+def", payload, signature))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("header segment is not valid unpadded base64url");
        assertThatThrownBy(() -> cryptoService.jwtDecode(
                new JwtDecodeRequest(compact(header, "abcde", signature))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("payload segment is not valid unpadded base64url");
        assertThatThrownBy(() -> cryptoService.jwtDecode(
                new JwtDecodeRequest(compact(header, payload, "a/b+c"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("signature segment is not valid unpadded base64url");
        assertThatThrownBy(() -> cryptoService.jwtDecode(
                new JwtDecodeRequest(compact(invalidUtf8, payload, signature))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("header segment is not valid UTF-8");
        assertThatThrownBy(() -> cryptoService.jwtDecode(
                new JwtDecodeRequest(compact(header, invalidUtf8, signature))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("payload segment is not valid UTF-8");
        assertThatThrownBy(() -> cryptoService.jwtDecode(
                new JwtDecodeRequest(compact(base64Url("[1,2]"), payload, signature))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("header must be a JSON object");
        assertThatThrownBy(() -> cryptoService.jwtDecode(
                new JwtDecodeRequest(compact(header, base64Url("\"just-a-string\""), signature))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("payload must be a JSON object");
        assertThatThrownBy(() -> cryptoService.jwtDecode(
                new JwtDecodeRequest(compact(base64Url("{\"alg\":\"HS256\"} true"), payload, signature))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("header must be a JSON object");
        assertThatThrownBy(() -> cryptoService.jwtDecode(
                new JwtDecodeRequest(compact(base64Url("{\"typ\":\"JWT\"}"), payload, signature))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("header.alg is required");
        assertThatThrownBy(() -> cryptoService.jwtDecode(
                new JwtDecodeRequest(compact(base64Url("{\"alg\":\"  \"}"), payload, signature))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("header.alg is required");
        assertThatThrownBy(() -> cryptoService.jwtDecode(
                new JwtDecodeRequest(compact(base64Url("{\"alg\":256}"), payload, signature))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("header.alg is required");
        assertThatThrownBy(() -> cryptoService.jwtDecode(
                new JwtDecodeRequest(compact(base64Url("{\"alg\":\"HS256\",\"typ\":1}"), payload, signature))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("header.typ must be a string");
    }

    // --- JWT verify (UTILTOOLS-224) -----------------------------------------------------------

    private static final String JWT_VERIFY_SECRET = "your-256-bit-secret";
    private static final String JWT_VERIFY_HS384_SECRET = "verify-secret-key";
    private static final String JWT_VERIFY_HS384_HEADER = "eyJhbGciOiJIUzM4NCIsInR5cCI6IkpXVCJ9";
    private static final String JWT_VERIFY_HS512_HEADER = "eyJhbGciOiJIUzUxMiIsInR5cCI6IkpXVCJ9";
    private static final String JWT_VERIFY_HS384_512_PAYLOAD =
            "eyJzdWIiOiI0MiIsInNjb3BlIjoidmVyaWZ5In0";
    private static final String JWT_VERIFY_HS384_SIGNATURE =
            "BkttpyeQp_r1rTK7JnhIV4ngMrLzQXQjAzlefTR226MC1Kwi3NLlKzv9n_8b243t";
    private static final String JWT_VERIFY_HS512_SIGNATURE =
            "yrd-UFExtP2eJ9KTMv7cd5xd7Uozvs7hUh_KoYTexNY9TLt2Wt5o86nFSUn32X-pEeDVsOMEv-dJvJ1cH-OdQA";

    private static String jwtMac(String jceAlgorithm, String signingInput, String secret) {
        try {
            Mac mac = Mac.getInstance(jceAlgorithm);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), jceAlgorithm));
            return base64Url(mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String jwtToken(String headerJson, String payloadJson, String jceAlgorithm,
            String secret) {
        String header = base64Url(headerJson);
        String payload = base64Url(payloadJson);
        return compact(header, payload, jwtMac(jceAlgorithm, header + "." + payload, secret));
    }

    @Test
    @DisplayName("jwtVerify - should verify the known HS256 vector")
    void jwtVerifyShouldAcceptKnownHs256Vector() {
        JwtVerifyResponse verified = cryptoService.jwtVerify(
                new JwtVerifyRequest(JWT_KNOWN_TOKEN, JWT_VERIFY_SECRET));

        assertThat(verified.algorithm()).isEqualTo("HS256");
        assertThat(verified.type()).isEqualTo("JWT");
        assertThat(verified.valid()).isTrue();
        assertThat(verified.signatureBytes()).isEqualTo(32);
        assertThat(verified.header().path("alg").asText()).isEqualTo("HS256");
        assertThat(verified.payload().path("sub").asText()).isEqualTo("1234567890");
        assertThat(verified.payload().path("name").asText()).isEqualTo("John Doe");
        assertThat(verified.payload().path("iat").asInt()).isEqualTo(1516239022);

        // The same token with the decode-only route still never claims verification.
        assertThat(cryptoService.jwtDecode(new JwtDecodeRequest(JWT_KNOWN_TOKEN)).verified()).isFalse();
    }

    @Test
    @DisplayName("jwtVerify - should verify HS384 and HS512 tokens and report the MAC length")
    void jwtVerifyShouldAcceptHs384AndHs512Tokens() {
        String hs384Token = compact(JWT_VERIFY_HS384_HEADER, JWT_VERIFY_HS384_512_PAYLOAD,
                JWT_VERIFY_HS384_SIGNATURE);
        String hs512Token = compact(JWT_VERIFY_HS512_HEADER, JWT_VERIFY_HS384_512_PAYLOAD,
                JWT_VERIFY_HS512_SIGNATURE);

        JwtVerifyResponse hs384 = cryptoService.jwtVerify(
                new JwtVerifyRequest(hs384Token, JWT_VERIFY_HS384_SECRET));
        assertThat(hs384.algorithm()).isEqualTo("HS384");
        assertThat(hs384.type()).isEqualTo("JWT");
        assertThat(hs384.valid()).isTrue();
        assertThat(hs384.signatureBytes()).isEqualTo(48);
        assertThat(hs384.payload().path("sub").asText()).isEqualTo("42");
        assertThat(hs384.payload().path("scope").asText()).isEqualTo("verify");

        JwtVerifyResponse hs512 = cryptoService.jwtVerify(
                new JwtVerifyRequest(hs512Token, JWT_VERIFY_HS384_SECRET));
        assertThat(hs512.algorithm()).isEqualTo("HS512");
        assertThat(hs512.valid()).isTrue();
        assertThat(hs512.signatureBytes()).isEqualTo(64);

        // A token signed with the wrong family must not verify under its own header.
        assertThat(cryptoService.jwtVerify(new JwtVerifyRequest(hs384Token, JWT_VERIFY_SECRET)).valid())
                .isFalse();
        // Determinism: the same request answers the same verdict every time.
        for (int i = 0; i < 3; i++) {
            assertThat(cryptoService.jwtVerify(new JwtVerifyRequest(hs512Token, JWT_VERIFY_HS384_SECRET)))
                    .isEqualTo(hs512);
        }
    }

    @Test
    @DisplayName("jwtVerify - should report invalid when the signing input is tampered")
    void jwtVerifyShouldReportInvalidForTamperedSigningInput() {
        String tamperedHeaderToken = compact(base64Url("{\"alg\":\"HS256\",\"typ\":\"JWT\",\"kid\":\"k2\"}"),
                JWT_PAYLOAD_SEGMENT, JWT_SIGNATURE_SEGMENT);
        String tamperedPayloadToken = compact(JWT_HEADER_SEGMENT,
                base64Url("{\"sub\":\"1234567890\",\"name\":\"John Doe\",\"iat\":1516239022,\"admin\":true}"),
                JWT_SIGNATURE_SEGMENT);

        assertThat(tamperedHeaderToken).isNotEqualTo(JWT_KNOWN_TOKEN);
        assertThat(tamperedPayloadToken).isNotEqualTo(JWT_KNOWN_TOKEN);

        JwtVerifyResponse tamperedHeader = cryptoService.jwtVerify(
                new JwtVerifyRequest(tamperedHeaderToken, JWT_VERIFY_SECRET));
        assertThat(tamperedHeader.algorithm()).isEqualTo("HS256");
        assertThat(tamperedHeader.valid()).isFalse();
        assertThat(tamperedHeader.signatureBytes()).isEqualTo(32);

        JwtVerifyResponse tamperedPayload = cryptoService.jwtVerify(
                new JwtVerifyRequest(tamperedPayloadToken, JWT_VERIFY_SECRET));
        assertThat(tamperedPayload.valid()).isFalse();
        assertThat(tamperedPayload.payload().path("admin").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("jwtVerify - should report invalid when one character of the signature is flipped")
    void jwtVerifyShouldReportInvalidForTamperedSignature() {
        String flipped = JWT_SIGNATURE_SEGMENT.substring(0, 3)
                + (JWT_SIGNATURE_SEGMENT.charAt(3) == 'A' ? 'B' : 'A')
                + JWT_SIGNATURE_SEGMENT.substring(4);
        assertThat(flipped).isNotEqualTo(JWT_SIGNATURE_SEGMENT);

        JwtVerifyResponse verified = cryptoService.jwtVerify(
                new JwtVerifyRequest(compact(JWT_HEADER_SEGMENT, JWT_PAYLOAD_SEGMENT, flipped),
                        JWT_VERIFY_SECRET));
        assertThat(verified.valid()).isFalse();
        assertThat(verified.signatureBytes()).isEqualTo(32);

        // A truncated signature is a mismatch too, never an exception.
        JwtVerifyResponse truncated = cryptoService.jwtVerify(new JwtVerifyRequest(
                compact(JWT_HEADER_SEGMENT, JWT_PAYLOAD_SEGMENT,
                        JWT_SIGNATURE_SEGMENT.substring(0, 20)), JWT_VERIFY_SECRET));
        assertThat(truncated.valid()).isFalse();
        assertThat(truncated.signatureBytes()).isEqualTo(15);
    }

    @Test
    @DisplayName("jwtVerify - should report invalid for the wrong secret")
    void jwtVerifyShouldReportInvalidForWrongSecret() {
        JwtVerifyResponse verified = cryptoService.jwtVerify(
                new JwtVerifyRequest(JWT_KNOWN_TOKEN, "your-256-bit-secreT"));
        assertThat(verified.algorithm()).isEqualTo("HS256");
        assertThat(verified.valid()).isFalse();
        assertThat(verified.signatureBytes()).isEqualTo(32);
        // The secret is never trimmed, so a padded secret is a different key.
        assertThat(cryptoService.jwtVerify(new JwtVerifyRequest(JWT_KNOWN_TOKEN,
                " " + JWT_VERIFY_SECRET + " ")).valid()).isFalse();
    }

    @Test
    @DisplayName("jwtVerify - should report invalid with zero signature bytes for an empty signature segment")
    void jwtVerifyShouldReportInvalidForEmptySignature() {
        JwtVerifyResponse verified = cryptoService.jwtVerify(new JwtVerifyRequest(
                compact(JWT_HEADER_SEGMENT, JWT_PAYLOAD_SEGMENT, ""), JWT_VERIFY_SECRET));

        assertThat(verified.algorithm()).isEqualTo("HS256");
        assertThat(verified.type()).isEqualTo("JWT");
        assertThat(verified.valid()).isFalse();
        assertThat(verified.signatureBytes()).isZero();
    }

    @Test
    @DisplayName("jwtVerify - should reject malformed compact tokens and non-object segments")
    void jwtVerifyShouldRejectMalformedCompactTokens() {
        String header = base64Url("{\"alg\":\"HS256\",\"typ\":\"JWT\"}");
        String payload = base64Url("{\"sub\":\"1\"}");
        String signature = jwtMac("HmacSHA256", header + "." + payload, JWT_VERIFY_SECRET);
        String paddedHeader = Base64.getUrlEncoder()
                .encodeToString("{\"alg\":\"HS256X\"}".getBytes(StandardCharsets.UTF_8));
        String paddedPayload = Base64.getUrlEncoder()
                .encodeToString("{\"sub\":\"1\"}".getBytes(StandardCharsets.UTF_8));
        String paddedSignature = Base64.getUrlEncoder().encodeToString(new byte[] {1, 2});
        String invalidUtf8 = base64Url(new byte[] {(byte) 0xC3, (byte) 0x28});

        assertThatThrownBy(() -> cryptoService.jwtVerify(
                new JwtVerifyRequest("two.segments", JWT_VERIFY_SECRET)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exactly three dot-separated segments");
        assertThatThrownBy(() -> cryptoService.jwtVerify(
                new JwtVerifyRequest(compact(header, payload, signature) + ".extra", JWT_VERIFY_SECRET)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exactly three dot-separated segments");
        assertThatThrownBy(() -> cryptoService.jwtVerify(
                new JwtVerifyRequest(compact("", payload, signature), JWT_VERIFY_SECRET)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("header segment must not be empty");
        assertThatThrownBy(() -> cryptoService.jwtVerify(
                new JwtVerifyRequest(compact(header, "", signature), JWT_VERIFY_SECRET)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("payload segment must not be empty");
        assertThatThrownBy(() -> cryptoService.jwtVerify(
                new JwtVerifyRequest(compact(paddedHeader, payload, signature), JWT_VERIFY_SECRET)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("header segment must not be base64url padded");
        assertThatThrownBy(() -> cryptoService.jwtVerify(
                new JwtVerifyRequest(compact(header, paddedPayload, signature), JWT_VERIFY_SECRET)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("payload segment must not be base64url padded");
        assertThatThrownBy(() -> cryptoService.jwtVerify(
                new JwtVerifyRequest(compact(header, payload, paddedSignature), JWT_VERIFY_SECRET)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("signature segment must not be base64url padded");
        assertThatThrownBy(() -> cryptoService.jwtVerify(
                new JwtVerifyRequest(compact("abc+def", payload, signature), JWT_VERIFY_SECRET)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("header segment is not valid unpadded base64url");
        assertThatThrownBy(() -> cryptoService.jwtVerify(
                new JwtVerifyRequest(compact(header, "abcde", signature), JWT_VERIFY_SECRET)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("payload segment is not valid unpadded base64url");
        assertThatThrownBy(() -> cryptoService.jwtVerify(
                new JwtVerifyRequest(compact(header, payload, "a/b+c"), JWT_VERIFY_SECRET)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("signature segment is not valid unpadded base64url");
        assertThatThrownBy(() -> cryptoService.jwtVerify(
                new JwtVerifyRequest(compact(invalidUtf8, payload, signature), JWT_VERIFY_SECRET)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("header segment is not valid UTF-8");
        assertThatThrownBy(() -> cryptoService.jwtVerify(
                new JwtVerifyRequest(compact(header, invalidUtf8, signature), JWT_VERIFY_SECRET)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("payload segment is not valid UTF-8");
        assertThatThrownBy(() -> cryptoService.jwtVerify(new JwtVerifyRequest(
                compact(base64Url("[1,2]"), payload, signature), JWT_VERIFY_SECRET)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("header must be a JSON object");
        assertThatThrownBy(() -> cryptoService.jwtVerify(new JwtVerifyRequest(
                compact(header, base64Url("\"just-a-string\""), signature), JWT_VERIFY_SECRET)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("payload must be a JSON object");
        assertThatThrownBy(() -> cryptoService.jwtVerify(new JwtVerifyRequest(
                compact(base64Url("{\"typ\":\"JWT\"}"), payload, signature), JWT_VERIFY_SECRET)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("header.alg is required");
        assertThatThrownBy(() -> cryptoService.jwtVerify(new JwtVerifyRequest(
                compact(base64Url("{\"alg\":\"  \"}"), payload, signature), JWT_VERIFY_SECRET)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("header.alg is required");
        assertThatThrownBy(() -> cryptoService.jwtVerify(new JwtVerifyRequest(
                compact(base64Url("{\"alg\":256}"), payload, signature), JWT_VERIFY_SECRET)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("header.alg is required");
        assertThatThrownBy(() -> cryptoService.jwtVerify(new JwtVerifyRequest(
                compact(base64Url("{\"alg\":\"HS256\",\"typ\":1}"), payload, signature),
                JWT_VERIFY_SECRET)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("header.typ must be a string");
    }

    @Test
    @DisplayName("jwtVerify - should reject alg=none and every non-HMAC algorithm")
    void jwtVerifyShouldRejectDisallowedAlgorithms() {
        String payload = base64Url("{\"sub\":\"1\"}");
        for (String alg : List.of("none", "None", "NONE", "RS256", "RS384", "RS512", "ES256", "ES384",
                "ES512", "PS256", "HS1", "HS256 ", "hs256", "HS512x", "EdDSA")) {
            String header = base64Url("{\"alg\":\"" + alg + "\",\"typ\":\"JWT\"}");
            String token = compact(header, payload, base64Url(new byte[] {1, 2, 3}));

            assertThatThrownBy(() -> cryptoService.jwtVerify(new JwtVerifyRequest(token, JWT_VERIFY_SECRET)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Unsupported JWT algorithm: ")
                    .hasMessageContaining("Supported: HS256, HS384, HS512")
                    .hasMessageNotContaining(token)
                    .hasMessageNotContaining(JWT_VERIFY_SECRET);
        }

        // alg=none with an empty signature is refused rather than answered valid=false.
        String noneToken = compact(base64Url("{\"alg\":\"none\"}"), payload, "");
        assertThatThrownBy(() -> cryptoService.jwtVerify(new JwtVerifyRequest(noneToken, JWT_VERIFY_SECRET)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported JWT algorithm: none");
    }

    @Test
    @DisplayName("jwtVerify - should enforce the same token and secret bounds as the HTTP contract")
    void jwtVerifyShouldRejectBlankAndOversizedFields() {
        assertThatThrownBy(() -> cryptoService.jwtVerify(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("request is required");
        assertThatThrownBy(() -> cryptoService.jwtVerify(new JwtVerifyRequest(null, JWT_VERIFY_SECRET)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("token is required");
        assertThatThrownBy(() -> cryptoService.jwtVerify(new JwtVerifyRequest("   ", JWT_VERIFY_SECRET)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("token is required");
        assertThatThrownBy(() -> cryptoService.jwtVerify(
                new JwtVerifyRequest("a".repeat(16385), JWT_VERIFY_SECRET)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("token must not exceed 16384 characters");
        assertThatThrownBy(() -> cryptoService.jwtVerify(new JwtVerifyRequest(JWT_KNOWN_TOKEN, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("secretKey is required");
        assertThatThrownBy(() -> cryptoService.jwtVerify(new JwtVerifyRequest(JWT_KNOWN_TOKEN, "  ")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("secretKey is required");
        assertThatThrownBy(() -> cryptoService.jwtVerify(
                new JwtVerifyRequest(JWT_KNOWN_TOKEN, "k".repeat(8193))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("secretKey must be at most 8192 characters");

        // A secret at exactly the 8192-character cap is used, not rejected: the documented token still
        // verifies only under its own key, so this answers valid=false rather than an error.
        JwtVerifyResponse atCapSecret = cryptoService.jwtVerify(
                new JwtVerifyRequest(JWT_KNOWN_TOKEN, "k".repeat(8192)));
        assertThat(atCapSecret.valid()).isFalse();
    }

    // --- JWT sign (UTILTOOLS-235) -------------------------------------------------------------

    private static final String JWT_SIGN_SECRET = "sign-secret-key-value";
    private static final String JWT_SIGN_PAYLOAD =
            "{\"sub\":\"1234567890\",\"name\":\"John Doe\",\"iat\":1516239022}";

    private static String jwtSignSegment(String token, int index) {
        return token.split("\\.", -1)[index];
    }

    private static String jwtSignHeaderText(String token) {
        return new String(Base64.getUrlDecoder().decode(jwtSignSegment(token, 0)),
                StandardCharsets.UTF_8);
    }

    private static String jwtSignPayloadText(String token) {
        return new String(Base64.getUrlDecoder().decode(jwtSignSegment(token, 1)),
                StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("jwtSign - should reproduce the known HS256 example token byte-for-byte")
    void jwtSignShouldReproduceTheKnownHs256Vector() {
        // Same payload and secret as the jwt.io HS256 example, so the minted token must equal the
        // token jwtDecode/jwtVerify already accept.
        JwtSignResponse signed = cryptoService.jwtSign(
                new JwtSignRequest(JWT_SIGN_PAYLOAD, JWT_VERIFY_SECRET, null, null));

        assertThat(signed.token()).isEqualTo(JWT_KNOWN_TOKEN);
        assertThat(signed.token()).endsWith("." + JWT_SIGNATURE_SEGMENT);
        assertThat(signed.token()).doesNotContain("=");
        assertThat(signed.token().split("\\.", -1)).hasSize(3);
        assertThat(jwtSignHeaderText(signed.token())).isEqualTo("{\"alg\":\"HS256\",\"typ\":\"JWT\"}");
        assertThat(jwtSignPayloadText(signed.token())).isEqualTo(JWT_SIGN_PAYLOAD);
        assertThat(signed.algorithm()).isEqualTo("HS256");
        assertThat(signed.type()).isEqualTo("JWT");
        assertThat(signed.signatureBytes()).isEqualTo(32);
        assertThat(signed.payload().path("sub").asText()).isEqualTo("1234567890");
        assertThat(signed.payload().path("name").asText()).isEqualTo("John Doe");
        assertThat(signed.payload().path("iat").asInt()).isEqualTo(1516239022);

        List<String> headerNames = new ArrayList<>();
        signed.header().fieldNames().forEachRemaining(headerNames::add);
        assertThat(headerNames).containsExactly("alg", "typ");
    }

    @Test
    @DisplayName("jwtSign - should sign HS384 and HS512 with full-length MACs")
    void jwtSignShouldSignHs384AndHs512WithFullLengthMacs() {
        for (String sent : List.of("hs384", "HS384", "Hs384")) {
            JwtSignResponse signed = cryptoService.jwtSign(
                    new JwtSignRequest(JWT_SIGN_PAYLOAD, JWT_SIGN_SECRET, sent, null));

            assertThat(signed.algorithm()).isEqualTo("HS384");
            assertThat(signed.type()).isEqualTo("JWT");
            assertThat(signed.signatureBytes()).isEqualTo(48);
            assertThat(jwtSignHeaderText(signed.token()))
                    .isEqualTo("{\"alg\":\"HS384\",\"typ\":\"JWT\"}");
            assertThat(Base64.getUrlDecoder().decode(jwtSignSegment(signed.token(), 2)))
                    .hasSize(48);

            JwtVerifyResponse verified = cryptoService.jwtVerify(
                    new JwtVerifyRequest(signed.token(), JWT_SIGN_SECRET));
            assertThat(verified.valid()).isTrue();
            assertThat(verified.algorithm()).isEqualTo("HS384");
            assertThat(verified.signatureBytes()).isEqualTo(48);
        }

        for (String sent : List.of("hs512", "HS512")) {
            JwtSignResponse signed = cryptoService.jwtSign(
                    new JwtSignRequest(JWT_SIGN_PAYLOAD, JWT_SIGN_SECRET, sent, null));

            assertThat(signed.algorithm()).isEqualTo("HS512");
            assertThat(signed.signatureBytes()).isEqualTo(64);
            assertThat(jwtSignHeaderText(signed.token()))
                    .isEqualTo("{\"alg\":\"HS512\",\"typ\":\"JWT\"}");
            assertThat(Base64.getUrlDecoder().decode(jwtSignSegment(signed.token(), 2)))
                    .hasSize(64);

            JwtVerifyResponse verified = cryptoService.jwtVerify(
                    new JwtVerifyRequest(signed.token(), JWT_SIGN_SECRET));
            assertThat(verified.valid()).isTrue();
            assertThat(verified.algorithm()).isEqualTo("HS512");
            assertThat(verified.signatureBytes()).isEqualTo(64);
        }
    }

    @Test
    @DisplayName("jwtSign - should apply the default algorithm and type")
    void jwtSignShouldApplyDefaultAlgorithmAndType() {
        JwtSignResponse signed = cryptoService.jwtSign(
                new JwtSignRequest(JWT_SIGN_PAYLOAD, JWT_SIGN_SECRET, null, null));

        assertThat(signed.algorithm()).isEqualTo("HS256");
        assertThat(signed.type()).isEqualTo("JWT");
        assertThat(signed.header().path("alg").asText()).isEqualTo("HS256");
        assertThat(signed.header().path("typ").asText()).isEqualTo("JWT");
        assertThat(jwtSignHeaderText(signed.token())).isEqualTo("{\"alg\":\"HS256\",\"typ\":\"JWT\"}");

        // A supplied typ is resolved verbatim, echoed in the response and echoed in the header.
        JwtSignResponse customTyp = cryptoService.jwtSign(
                new JwtSignRequest(JWT_SIGN_PAYLOAD, JWT_SIGN_SECRET, "hs256", "at+jwt"));
        assertThat(customTyp.algorithm()).isEqualTo("HS256");
        assertThat(customTyp.type()).isEqualTo("at+jwt");
        assertThat(jwtSignHeaderText(customTyp.token()))
                .isEqualTo("{\"alg\":\"HS256\",\"typ\":\"at+jwt\"}");
    }

    @Test
    @DisplayName("jwtSign - should be deterministic for repeated calls")
    void jwtSignShouldBeDeterministicForRepeatedCalls() {
        JwtSignRequest request = new JwtSignRequest(JWT_SIGN_PAYLOAD, JWT_SIGN_SECRET, "HS512", null);

        String first = cryptoService.jwtSign(request).token();
        for (int i = 0; i < 4; i++) {
            // No clock and no randomness enter the answer: the token is byte-identical every time.
            assertThat(cryptoService.jwtSign(
                    new JwtSignRequest(JWT_SIGN_PAYLOAD, JWT_SIGN_SECRET, "HS512", null)).token())
                    .isEqualTo(first);
        }
        assertThat(cryptoService.jwtSign(request).token()).isEqualTo(first);
    }

    @Test
    @DisplayName("jwtSign - should round-trip through jwtVerify and jwtDecode")
    void jwtSignShouldRoundTripThroughJwtVerifyAndJwtDecode() {
        JwtSignResponse signed = cryptoService.jwtSign(
                new JwtSignRequest(JWT_SIGN_PAYLOAD, JWT_SIGN_SECRET, null, null));

        JwtVerifyResponse verified = cryptoService.jwtVerify(
                new JwtVerifyRequest(signed.token(), JWT_SIGN_SECRET));
        assertThat(verified.valid()).isTrue();
        assertThat(verified.algorithm()).isEqualTo("HS256");
        assertThat(verified.type()).isEqualTo("JWT");
        assertThat(verified.signatureBytes()).isEqualTo(signed.signatureBytes());
        assertThat(verified.payload().path("iat").asInt()).isEqualTo(1516239022);

        JwtDecodeResponse decoded = cryptoService.jwtDecode(new JwtDecodeRequest(signed.token()));
        assertThat(decoded.algorithm()).isEqualTo("HS256");
        assertThat(decoded.type()).isEqualTo("JWT");
        assertThat(decoded.payload()).isEqualTo(signed.payload());
        assertThat(decoded.signaturePresent()).isTrue();
        assertThat(decoded.signatureBytes()).isEqualTo(32);
        assertThat(decoded.verified()).isFalse();
    }

    @Test
    @DisplayName("jwtSign - should fail verification when tampered or signed with another secret")
    void jwtSignShouldFailVerificationWhenTamperedOrWrongSecret() {
        JwtSignResponse signed = cryptoService.jwtSign(
                new JwtSignRequest(JWT_SIGN_PAYLOAD, JWT_SIGN_SECRET, null, null));
        String[] segments = signed.token().split("\\.", -1);

        // Tampered payload: re-encoded with one claim changed, so it is still valid JSON and the
        // MAC mismatch answers valid=false instead of a parse error.
        String tamperedPayload = compact(segments[0],
                base64Url("{\"sub\":\"1234567890\",\"name\":\"John Doe\",\"iat\":1516239023}"),
                segments[2]);
        assertThat(tamperedPayload).isNotEqualTo(signed.token());
        assertThat(cryptoService.jwtVerify(
                new JwtVerifyRequest(tamperedPayload, JWT_SIGN_SECRET)).valid()).isFalse();

        // Tampered signature: one flipped character inside the base64url alphabet keeps the segment
        // decodable to the same 32 bytes, so only the MAC comparison fails.
        char flipped = segments[2].charAt(0) == 'S' ? 'T' : 'S';
        String tamperedSignature = compact(segments[0], segments[1],
                flipped + segments[2].substring(1));
        assertThat(tamperedSignature).isNotEqualTo(signed.token());
        assertThat(cryptoService.jwtVerify(
                new JwtVerifyRequest(tamperedSignature, JWT_SIGN_SECRET)).valid()).isFalse();

        // A wrong secret, and the right secret with surrounding whitespace (never trimmed), both fail.
        assertThat(cryptoService.jwtVerify(
                new JwtVerifyRequest(signed.token(), "wrong-secret-value")).valid()).isFalse();
        assertThat(cryptoService.jwtVerify(new JwtVerifyRequest(signed.token(),
                " " + JWT_SIGN_SECRET + " ")).valid()).isFalse();
    }

    @Test
    @DisplayName("jwtSign - should preserve payload member order in the signed segment")
    void jwtSignShouldPreservePayloadMemberOrder() {
        String ordered = "{\"b\":1,\"a\":2,\"z\":{\"y\":3,\"x\":4}}";
        JwtSignResponse signed = cryptoService.jwtSign(
                new JwtSignRequest(ordered, JWT_SIGN_SECRET, null, null));

        // The signed bytes are the compact re-serialisation in the caller's order, not a sorted form.
        assertThat(jwtSignPayloadText(signed.token())).isEqualTo(ordered);
        List<String> topLevel = new ArrayList<>();
        signed.payload().fieldNames().forEachRemaining(topLevel::add);
        assertThat(topLevel).containsExactly("b", "a", "z");
        List<String> nested = new ArrayList<>();
        signed.payload().path("z").fieldNames().forEachRemaining(nested::add);
        assertThat(nested).containsExactly("y", "x");

        JwtDecodeResponse decoded = cryptoService.jwtDecode(new JwtDecodeRequest(signed.token()));
        List<String> decodedTopLevel = new ArrayList<>();
        decoded.payload().fieldNames().forEachRemaining(decodedTopLevel::add);
        assertThat(decodedTopLevel).containsExactly("b", "a", "z");
        assertThat(cryptoService.jwtVerify(
                new JwtVerifyRequest(signed.token(), JWT_SIGN_SECRET)).valid()).isTrue();
    }

    @Test
    @DisplayName("jwtSign - should reject malformed, non-object, unsupported-algorithm and over-bound input")
    void jwtSignShouldRejectMalformedNonObjectUnsupportedAlgorithmAndBounds() {
        // G1 request present, G2 payload present, G3 payload bound.
        assertThatThrownBy(() -> cryptoService.jwtSign(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("request is required");
        assertThatThrownBy(() -> cryptoService.jwtSign(
                new JwtSignRequest(null, JWT_SIGN_SECRET, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("payload is required");
        assertThatThrownBy(() -> cryptoService.jwtSign(
                new JwtSignRequest("   ", JWT_SIGN_SECRET, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("payload is required");
        assertThatThrownBy(() -> cryptoService.jwtSign(
                new JwtSignRequest("a".repeat(10001), JWT_SIGN_SECRET, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("payload must not exceed 10000 characters");

        // G4 secretKey present, G5 secretKey bound.
        assertThatThrownBy(() -> cryptoService.jwtSign(
                new JwtSignRequest(JWT_SIGN_PAYLOAD, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("secretKey is required");
        assertThatThrownBy(() -> cryptoService.jwtSign(
                new JwtSignRequest(JWT_SIGN_PAYLOAD, "  ", null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("secretKey is required");
        assertThatThrownBy(() -> cryptoService.jwtSign(
                new JwtSignRequest(JWT_SIGN_PAYLOAD, "k".repeat(8193), null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("secretKey must be at most 8192 characters");

        // G6 malformed JSON (including trailing content), G7 non-object JSON.
        for (String malformed : List.of("{\"a\":", "{\"a\":1} {\"b\":2}", "{,}")) {
            assertThatThrownBy(() -> cryptoService.jwtSign(
                    new JwtSignRequest(malformed, JWT_SIGN_SECRET, null, null)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("payload must be valid JSON");
        }
        for (String nonObject : List.of("[1,2]", "\"text\"", "123", "null", "true")) {
            assertThatThrownBy(() -> cryptoService.jwtSign(
                    new JwtSignRequest(nonObject, JWT_SIGN_SECRET, null, null)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("payload must be a JSON object");
        }

        // G8 blank and non-allowlisted algorithms.
        assertThatThrownBy(() -> cryptoService.jwtSign(
                new JwtSignRequest(JWT_SIGN_PAYLOAD, JWT_SIGN_SECRET, "  ", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("algorithm must not be blank");
        for (String disallowed : List.of("RS256", "none", "HS128", "HS256X")) {
            assertThatThrownBy(() -> cryptoService.jwtSign(
                    new JwtSignRequest(JWT_SIGN_PAYLOAD, JWT_SIGN_SECRET, disallowed, null)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Unsupported JWT algorithm: " + disallowed
                            + ". Supported: HS256, HS384, HS512");
        }

        // G9 blank, non-printable and over-bound types.
        assertThatThrownBy(() -> cryptoService.jwtSign(
                new JwtSignRequest(JWT_SIGN_PAYLOAD, JWT_SIGN_SECRET, null, "  ")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("type must not be blank");
        for (String nonPrintable : List.of("J\nT", "JWT ", "JWT\u0001")) {
            assertThatThrownBy(() -> cryptoService.jwtSign(
                    new JwtSignRequest(JWT_SIGN_PAYLOAD, JWT_SIGN_SECRET, null, nonPrintable)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("type must contain only printable ASCII characters");
        }
        assertThatThrownBy(() -> cryptoService.jwtSign(
                new JwtSignRequest(JWT_SIGN_PAYLOAD, JWT_SIGN_SECRET, null, "t".repeat(257))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("type must not exceed 256 characters");
        // The length bound wins over the printable gate when a type is both over-bound and non-printable.
        assertThatThrownBy(() -> cryptoService.jwtSign(
                new JwtSignRequest(JWT_SIGN_PAYLOAD, JWT_SIGN_SECRET, null, "t".repeat(257) + "\n")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("type must not exceed 256 characters");

        // The payload bound is inclusive: 10000 characters of JSON still signs.
        String atCap = "{\"a\":\"" + "a".repeat(9992) + "\"}";
        assertThat(atCap).hasSize(10000);
        JwtSignResponse signedAtCap = cryptoService.jwtSign(
                new JwtSignRequest(atCap, JWT_SIGN_SECRET, null, null));
        assertThat(signedAtCap.signatureBytes()).isEqualTo(32);
        assertThat(cryptoService.jwtVerify(
                new JwtVerifyRequest(signedAtCap.token(), JWT_SIGN_SECRET)).valid()).isTrue();
    }

    // --- hex (UTILTOOLS-152) ------------------------------------------------------------------

    @Test
    @DisplayName("hex - should encode two uppercase digits per UTF-8 byte")
    void hexShouldEncodeUppercasePerByte() {
        assertThat(cryptoService.hex(new HexRequest("ENCODE", "Hello World")))
                .isEqualTo(new HexResponse("ENCODE", "48656C6C6F20576F726C64"));
        // Case-insensitive action, output always uppercase.
        assertThat(cryptoService.hex(new HexRequest("encode", "Hello World")).result())
                .isEqualTo("48656C6C6F20576F726C64");
        assertThat(cryptoService.hex(new HexRequest("EnCoDe", "Hello World")).action()).isEqualTo("ENCODE");
        // RFC 4648 vectors: leading zero byte survives as "00", one byte is always two digits.
        assertThat(cryptoService.hex(new HexRequest("ENCODE", "\u0000")).result()).isEqualTo("00");
        assertThat(cryptoService.hex(new HexRequest("ENCODE", "\u0000\u0000\u0001")).result()).isEqualTo("000001");
        assertThat(cryptoService.hex(new HexRequest("ENCODE", "A")).result()).isEqualTo("41");
        assertThat(cryptoService.hex(new HexRequest("ENCODE", "f")).result()).isEqualTo("66");
        assertThat(cryptoService.hex(new HexRequest("ENCODE", "foobar")).result()).isEqualTo("666F6F626172");
        // Multi-byte UTF-8 (2-, 3- and 4-byte sequences).
        assertThat(cryptoService.hex(new HexRequest("ENCODE", "\u00e9")).result()).isEqualTo("C3A9");
        assertThat(cryptoService.hex(new HexRequest("ENCODE", "\u65e5")).result()).isEqualTo("E697A5");
        assertThat(cryptoService.hex(new HexRequest("ENCODE", "\ud83d\ude80")).result()).isEqualTo("F09F9A80");
    }

    @Test
    @DisplayName("hex - should decode case-insensitively and round-trip Unicode")
    void hexShouldDecodeCaseInsensitivelyAndRoundTripUnicode() {
        assertThat(cryptoService.hex(new HexRequest("DECODE", "48656c6c6f20576f726c64")))
                .isEqualTo(new HexResponse("DECODE", "Hello World"));
        assertThat(cryptoService.hex(new HexRequest("DECODE", "48656C6C6F20576F726C64")).result())
                .isEqualTo("Hello World");
        assertThat(cryptoService.hex(new HexRequest("decode", "666f6f626172")).action()).isEqualTo("DECODE");
        // Outer whitespace (including tabs/newlines) is trimmed before decoding.
        assertThat(cryptoService.hex(new HexRequest("DECODE", "  48656C6C6F20576F726C64\n")).result())
                .isEqualTo("Hello World");
        assertThat(cryptoService.hex(new HexRequest("DECODE", "\tE697A5 ")).result()).isEqualTo("\u65e5");

        for (String sample : List.of("Hello World", "Gr\u00fc\u00dfe", "\u65e5\u672c\u8a9e",
                "\ud83d\ude80 rocket", " caf\u00e9 ", "\u0000null byte", "mixed 123 !@#")) {
            String encoded = cryptoService.hex(new HexRequest("ENCODE", sample)).result();
            assertThat(cryptoService.hex(new HexRequest("DECODE", encoded)).result()).isEqualTo(sample);
        }
    }

    @Test
    @DisplayName("hex - should be deterministic across repeated calls")
    void hexShouldBeDeterministicAcrossRepeatedCalls() {
        String encoded = cryptoService.hex(new HexRequest("ENCODE", "determinism \u2603")).result();
        for (int i = 0; i < 5; i++) {
            assertThat(cryptoService.hex(new HexRequest("ENCODE", "determinism \u2603")).result())
                    .isEqualTo(encoded);
        }
        String decoded = cryptoService.hex(new HexRequest("DECODE", encoded)).result();
        for (int i = 0; i < 5; i++) {
            assertThat(cryptoService.hex(new HexRequest("DECODE", encoded)).result()).isEqualTo(decoded);
        }
    }

    @Test
    @DisplayName("hex - should reject odd length, non-hex characters, invalid UTF-8 and bad actions")
    void hexShouldRejectInvalidInput() {
        assertThatThrownBy(() -> cryptoService.hex(new HexRequest("DECODE", "ABC")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("even number of hexadecimal digits");
        assertThatThrownBy(() -> cryptoService.hex(new HexRequest("DECODE", "4865G6")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("non-hexadecimal character");
        // Even-length input carrying an embedded space (the space itself is the offending character).
        assertThatThrownBy(() -> cryptoService.hex(new HexRequest("DECODE", "41  42")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("non-hexadecimal character");
        assertThatThrownBy(() -> cryptoService.hex(new HexRequest("DECODE", "0x48")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("non-hexadecimal character");
        // 'G' is rejected, and so is a full-width digit that Character.digit(_, 16) would otherwise accept.
        assertThatThrownBy(() -> cryptoService.hex(new HexRequest("DECODE", "\uff11\uff12")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("non-hexadecimal character");
        // 0xFF is never valid UTF-8; 0xC3 alone is a truncated 2-byte sequence.
        assertThatThrownBy(() -> cryptoService.hex(new HexRequest("DECODE", "FF")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not valid UTF-8");
        assertThatThrownBy(() -> cryptoService.hex(new HexRequest("DECODE", "C3")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not valid UTF-8");
        assertThatThrownBy(() -> cryptoService.hex(new HexRequest("ROT13", "foobar")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ENCODE or DECODE");
        assertThatThrownBy(() -> cryptoService.hex(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("action must not be blank");
    }

    @Test
    @DisplayName("hex - should enforce the 8192-character cap in the service guard")
    void hexShouldEnforceContentCapInServiceGuard() {
        // 4096 bytes encode to exactly 8192 hex characters, so the encode output sits at the cap and the
        // decode side can consume it unchanged.
        String payload = "a".repeat(4096);
        String atCapEncoded = cryptoService.hex(new HexRequest("ENCODE", payload)).result();
        assertThat(atCapEncoded).hasSize(8192);
        assertThat(cryptoService.hex(new HexRequest("DECODE", atCapEncoded)).result()).isEqualTo(payload);

        String overCap = "a".repeat(8193);
        assertThatThrownBy(() -> cryptoService.hex(new HexRequest("ENCODE", overCap)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content must be at most 8192 characters");
        assertThatThrownBy(() -> cryptoService.hex(new HexRequest("DECODE", "A".repeat(8193))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content must be at most 8192 characters");
    }

    // --- checksum (UTILTOOLS-157) -------------------------------------------------------------

    @Test
    @DisplayName("checksum - should match the published CRC32, CRC32C and Adler32 vectors")
    void shouldMatchKnownChecksumVectors() {
        ChecksumResponse crc32 = cryptoService.checksum(new ChecksumRequest("CRC32", "123456789"));
        assertThat(crc32.algorithm()).isEqualTo("CRC32");
        assertThat(crc32.checksum()).isEqualTo("CBF43926");
        assertThat(crc32.value()).isEqualTo(3421780262L);

        ChecksumResponse crc32c = cryptoService.checksum(new ChecksumRequest("CRC32C", "123456789"));
        assertThat(crc32c.algorithm()).isEqualTo("CRC32C");
        assertThat(crc32c.checksum()).isEqualTo("E3069283");
        assertThat(crc32c.value()).isEqualTo(3808858755L);

        ChecksumResponse adler32 = cryptoService.checksum(new ChecksumRequest("ADLER32", "123456789"));
        assertThat(adler32.algorithm()).isEqualTo("ADLER32");
        // 091E01DE proves the leading zero survives the 8-digit formatting.
        assertThat(adler32.checksum()).isEqualTo("091E01DE");
        assertThat(adler32.value()).isEqualTo(152961502L);
    }

    @Test
    @DisplayName("checksum - should normalise case, honour the 8192 cap and zero-pad empty content")
    void shouldComputeAllThreeChecksumsCaseInsensitively() {
        // Case-insensitive normalisation: the response echoes the uppercase form for every spelling.
        assertThat(cryptoService.checksum(new ChecksumRequest("crc32", "123456789")))
                .isEqualTo(new ChecksumResponse("CRC32", "CBF43926", 3421780262L));
        assertThat(cryptoService.checksum(new ChecksumRequest("Crc32c", "123456789")))
                .isEqualTo(new ChecksumResponse("CRC32C", "E3069283", 3808858755L));
        assertThat(cryptoService.checksum(new ChecksumRequest("adler32", "123456789")))
                .isEqualTo(new ChecksumResponse("ADLER32", "091E01DE", 152961502L));

        // The hex output is always 8 uppercase digits and always equals the decimal value.
        ChecksumResponse wide = cryptoService.checksum(new ChecksumRequest("CRC32", "The quick brown fox"));
        assertThat(wide.checksum()).hasSize(8).matches("^[0-9A-F]{8}$");
        assertThat(Long.parseLong(wide.checksum(), 16)).isEqualTo(wide.value());

        // Empty content: CRC32 of zero bytes is 0, Adler32 of zero bytes is 1 — both zero-padded to 8.
        assertThat(cryptoService.checksum(new ChecksumRequest("CRC32", "")))
                .isEqualTo(new ChecksumResponse("CRC32", "00000000", 0L));
        assertThat(cryptoService.checksum(new ChecksumRequest("ADLER32", "")))
                .isEqualTo(new ChecksumResponse("ADLER32", "00000001", 1L));

        // UTF-8 bytes only: a multi-byte payload checksums over its encoded bytes, not its chars.
        String unicode = "\u00e9\u00e9";
        ChecksumResponse utf8 = cryptoService.checksum(new ChecksumRequest("CRC32", unicode));
        java.util.zip.CRC32 reference = new java.util.zip.CRC32();
        byte[] bytes = unicode.getBytes(StandardCharsets.UTF_8);
        reference.update(bytes, 0, bytes.length);
        assertThat(utf8.value()).isEqualTo(reference.getValue());

        // 8192 characters is accepted, 8193 is rejected by the service guard.
        String atCap = "a".repeat(8192);
        ChecksumResponse capped = cryptoService.checksum(new ChecksumRequest("CRC32", atCap));
        assertThat(capped.checksum()).hasSize(8);
        assertThatThrownBy(() -> cryptoService.checksum(new ChecksumRequest("CRC32", "a".repeat(8193))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content must be at most 8192 characters");
    }

    @Test
    @DisplayName("checksum - should reject unsupported algorithms and missing fields")
    void shouldRejectUnsupportedChecksumAlgorithm() {
        // Unknown algorithm: the message names every allowed value.
        assertThatThrownBy(() -> cryptoService.checksum(new ChecksumRequest("SHA256", "123456789")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("CRC32")
                .hasMessageContaining("CRC32C")
                .hasMessageContaining("ADLER32")
                .hasMessageContaining("got: SHA256");
        // No trimming: the whitespace-padded spelling fails exactly like the DTO @Pattern does.
        assertThatThrownBy(() -> cryptoService.checksum(new ChecksumRequest(" crc32 ", "123456789")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("algorithm must be one of CRC32, CRC32C or ADLER32");

        assertThatThrownBy(() -> cryptoService.checksum(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("request is required");
        assertThatThrownBy(() -> cryptoService.checksum(new ChecksumRequest("  ", "123456789")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("algorithm is required");
        assertThatThrownBy(() -> cryptoService.checksum(new ChecksumRequest("CRC32", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content is required");
    }

    @Test
    @DisplayName("idn - should convert the known Unicode/Punycode vectors in both directions")
    void shouldConvertIdnKnownVectors() {
        IdnResponse munich = cryptoService.idn(new IdnRequest("ENCODE", "münchen.de"));
        assertThat(munich.action()).isEqualTo("ENCODE");
        assertThat(munich.input()).isEqualTo("münchen.de");
        assertThat(munich.result()).isEqualTo("xn--mnchen-3ya.de");
        assertThat(munich.ascii()).isEqualTo("xn--mnchen-3ya.de");
        assertThat(munich.unicode()).isEqualTo("münchen.de");
        assertThat(munich.changed()).isTrue();

        IdnResponse buecher = cryptoService.idn(new IdnRequest("ENCODE", "bücher.example"));
        assertThat(buecher.result()).isEqualTo("xn--bcher-kva.example");
        assertThat(buecher.ascii()).isEqualTo("xn--bcher-kva.example");
        assertThat(buecher.unicode()).isEqualTo("bücher.example");

        // DECODE walks the same vector back; ascii stays the Punycode form.
        IdnResponse decodeMunich = cryptoService.idn(new IdnRequest("DECODE", "xn--mnchen-3ya.de"));
        assertThat(decodeMunich.action()).isEqualTo("DECODE");
        assertThat(decodeMunich.input()).isEqualTo("xn--mnchen-3ya.de");
        assertThat(decodeMunich.result()).isEqualTo("münchen.de");
        assertThat(decodeMunich.ascii()).isEqualTo("xn--mnchen-3ya.de");
        assertThat(decodeMunich.unicode()).isEqualTo("münchen.de");
        assertThat(decodeMunich.changed()).isTrue();

        IdnResponse decodeBuecher = cryptoService.idn(new IdnRequest("DECODE", "xn--bcher-kva.example"));
        assertThat(decodeBuecher.result()).isEqualTo("bücher.example");
        assertThat(decodeBuecher.ascii()).isEqualTo("xn--bcher-kva.example");

        // Already-ASCII input is unchanged by ENCODE.
        IdnResponse ascii = cryptoService.idn(new IdnRequest("ENCODE", "example.com"));
        assertThat(ascii.result()).isEqualTo("example.com");
        assertThat(ascii.ascii()).isEqualTo("example.com");
        assertThat(ascii.unicode()).isEqualTo("example.com");
        assertThat(ascii.changed()).isFalse();

        // DECODE of an already-Unicode name reports changed == false, not an error.
        IdnResponse unicodeDecode = cryptoService.idn(new IdnRequest("DECODE", "münchen.de"));
        assertThat(unicodeDecode.result()).isEqualTo("münchen.de");
        assertThat(unicodeDecode.changed()).isFalse();
    }

    @Test
    @DisplayName("idn - should fold case, trim the domain and reject invalid names")
    void shouldNormaliseIdnActionAndRejectInvalidNames() {
        // Action is normalised with Locale.ROOT and the domain is trimmed before conversion.
        IdnResponse folded = cryptoService.idn(new IdnRequest("encode", "  MÜNCHEN.DE  "));
        assertThat(folded.action()).isEqualTo("ENCODE");
        assertThat(folded.input()).isEqualTo("MÜNCHEN.DE");
        assertThat(folded.result()).isEqualTo("xn--mnchen-3ya.DE");
        assertThat(folded.unicode()).isEqualTo("MÜNCHEN.DE");
        assertThat(folded.changed()).isTrue();

        // DECODE of the uppercase ACE form is accepted (the ACE prefix is case-insensitive).
        IdnResponse lowerCase = cryptoService.idn(new IdnRequest("decode", "XN--MNCHEN-3YA.DE"));
        assertThat(lowerCase.action()).isEqualTo("DECODE");
        assertThat(lowerCase.result()).isEqualTo("MüNCHEN.DE");
        assertThat(lowerCase.ascii()).isEqualTo("XN--MNCHEN-3YA.DE");

        assertThatThrownBy(() -> cryptoService.idn(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("request is required");
        assertThatThrownBy(() -> cryptoService.idn(new IdnRequest(null, "münchen.de")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("action must not be blank");
        assertThatThrownBy(() -> cryptoService.idn(new IdnRequest("  ", "münchen.de")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("action must not be blank");
        assertThatThrownBy(() -> cryptoService.idn(new IdnRequest("PUNYCODE", "münchen.de")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid action: PUNYCODE");
        assertThatThrownBy(() -> cryptoService.idn(new IdnRequest("ENCODE", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("domain must not be blank");
        assertThatThrownBy(() -> cryptoService.idn(new IdnRequest("ENCODE", "   ")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("domain must not be blank");

        // Empty label, non-LDH ASCII and a 64-octet label are all invalid names.
        assertThatThrownBy(() -> cryptoService.idn(new IdnRequest("ENCODE", "a..b")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid domain");
        assertThatThrownBy(() -> cryptoService.idn(new IdnRequest("ENCODE", "a_b.example")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid domain");
        String longLabel = "a".repeat(64) + ".example";
        assertThatThrownBy(() -> cryptoService.idn(new IdnRequest("ENCODE", longLabel)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid domain");
        // The 253-character bound is measured on the converted ASCII form.
        String longAscii = String.join(".", java.util.Collections.nCopies(4, "a".repeat(63)));
        assertThat(longAscii).hasSize(255);
        assertThatThrownBy(() -> cryptoService.idn(new IdnRequest("ENCODE", longAscii)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("253");
    }

    @Test
    @DisplayName("idn - should reject a label in the 1001..1024 code-unit window as a caller fault")
    void shouldRejectIdnLabelBeyondThePunycodeEncoderLimit() {
        // @Size(max = 1024) on IdnRequest admits these names, but IDN.toASCII caps each label at 1000
        // code units and, from 1001 onwards, raises a plain RuntimeException. Both shapes must surface
        // as IllegalArgumentException (HTTP 400) rather than falling through to the 500 handler.
        String atEncoderLimit = "ü".repeat(1001);
        assertThatThrownBy(() -> cryptoService.idn(new IdnRequest("ENCODE", atEncoderLimit)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid domain");

        String atDtoCap = "ü".repeat(1024);
        assertThatThrownBy(() -> cryptoService.idn(new IdnRequest("ENCODE", atDtoCap)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid domain");

        // The bounded 1000-code-unit label is still rejected by the JDK itself, not by the pre-check.
        assertThatThrownBy(() -> cryptoService.idn(new IdnRequest("ENCODE", "ü".repeat(1000))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid domain");

        // The DECODE path runs the same guard, and a replay payload has no bean validation behind it.
        assertThatThrownBy(() -> cryptoService.idn(new IdnRequest("DECODE", "a." + "ü".repeat(1023))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid domain");
    }

    // RFC 4231 test case 2: key "Jefe", data "what do ya want for nothing?".
    private static final String HMAC_RFC4231_SECRET = "Jefe";
    private static final String HMAC_RFC4231_CONTENT = "what do ya want for nothing?";
    private static final String HMAC_RFC4231_SHA256 =
            "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843";

    @Test
    @DisplayName("hmacVerify - should accept the RFC 4231 HMAC-SHA256 vector in constant time")
    void shouldVerifyRfc4231HmacSha256Vector() {
        HmacVerifyResponse response = cryptoService.hmacVerify(
                new HmacVerifyRequest("SHA-256", HMAC_RFC4231_CONTENT, HMAC_RFC4231_SECRET, HMAC_RFC4231_SHA256));

        assertThat(response.valid()).isTrue();
        assertThat(response.algorithm()).isEqualTo("HmacSHA256");
    }

    @Test
    @DisplayName("hmacVerify - should reuse hash() algorithm aliases and accept upper-case hex")
    void shouldReuseHashAlgorithmNormalisation() {
        HmacVerifyResponse alias = cryptoService.hmacVerify(new HmacVerifyRequest(
                "sha256", HMAC_RFC4231_CONTENT, HMAC_RFC4231_SECRET, HMAC_RFC4231_SHA256.toUpperCase()));
        assertThat(alias.valid()).isTrue();
        assertThat(alias.algorithm()).isEqualTo("HmacSHA256");

        // hash() and hmacVerify() must agree on the digest material: the generated HMAC verifies.
        HashResponse generated = cryptoService.hash(new HashRequest("SHA-256", HMAC_RFC4231_CONTENT, HMAC_RFC4231_SECRET));
        assertThat(cryptoService.hmacVerify(
                new HmacVerifyRequest("SHA-256", HMAC_RFC4231_CONTENT, HMAC_RFC4231_SECRET, generated.digest())).valid())
                .isTrue();
    }

    @Test
    @DisplayName("hmacVerify - should return valid=false for a well-formed signature over different content")
    void shouldRejectMismatchedSignature() {
        HmacVerifyResponse response = cryptoService.hmacVerify(
                new HmacVerifyRequest("SHA-256", "what do ya want for nothing!", HMAC_RFC4231_SECRET, HMAC_RFC4231_SHA256));
        assertThat(response.valid()).isFalse();
        assertThat(response.algorithm()).isEqualTo("HmacSHA256");

        // Same content, wrong key: a well-formed but non-matching signature is a false verdict, not an error.
        HmacVerifyResponse wrongKey = cryptoService.hmacVerify(
                new HmacVerifyRequest("SHA-256", HMAC_RFC4231_CONTENT, "Jef3", HMAC_RFC4231_SHA256));
        assertThat(wrongKey.valid()).isFalse();

        // Same length as a real SHA-256 MAC, different bytes.
        HmacVerifyResponse flipped = cryptoService.hmacVerify(new HmacVerifyRequest(
                "SHA-256", HMAC_RFC4231_CONTENT, HMAC_RFC4231_SECRET,
                HMAC_RFC4231_SHA256.substring(0, 63) + "4"));
        assertThat(flipped.valid()).isFalse();
    }

    @Test
    @DisplayName("hmacVerify - should reject non-hex and odd-length signatures as caller faults")
    void shouldRejectMalformedSignature() {
        assertThatThrownBy(() -> cryptoService.hmacVerify(
                new HmacVerifyRequest("SHA-256", HMAC_RFC4231_CONTENT, HMAC_RFC4231_SECRET, "not-hex-at-all")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("hexadecimal");

        assertThatThrownBy(() -> cryptoService.hmacVerify(
                new HmacVerifyRequest("SHA-256", HMAC_RFC4231_CONTENT, HMAC_RFC4231_SECRET, HMAC_RFC4231_SHA256 + "a")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("even-length");

        assertThatThrownBy(() -> cryptoService.hmacVerify(new HmacVerifyRequest("SHA-256", HMAC_RFC4231_CONTENT,
                HMAC_RFC4231_SECRET, "5bdcc146bf60754e6a042426089575c7zz")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("hexadecimal");

        // Whitespace around a valid signature is trimmed, an all-blank one is a caller fault.
        assertThat(cryptoService.hmacVerify(new HmacVerifyRequest(
                "SHA-256", HMAC_RFC4231_CONTENT, HMAC_RFC4231_SECRET, "  " + HMAC_RFC4231_SHA256 + "\n")).valid())
                .isTrue();
        assertThatThrownBy(() -> cryptoService.hmacVerify(
                new HmacVerifyRequest("SHA-256", HMAC_RFC4231_CONTENT, HMAC_RFC4231_SECRET, "   ")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("signature");
    }

    // ---------------------------------------------------------------- RFC 6238 TOTP

    /** RFC 6238 Appendix B: SHA-1, ASCII secret "12345678901234567890", 8 digits, 30-second step. */
    private static final String TOTP_RFC_SECRET = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";

    @Test
    @DisplayName("totp - should match the RFC 6238 Appendix B SHA-1 vectors")
    void shouldMatchRfc6238AppendixBVectors() {
        String[][] vectors = {
                {"59", "94287082"},
                {"1111111109", "07081804"},
                {"1111111111", "14050471"},
                {"1234567890", "89005924"},
                {"2000000000", "69279037"},
                {"20000000000", "65353130"}
        };
        for (String[] vector : vectors) {
            long timestamp = Long.parseLong(vector[0]);
            long expectedCounter = timestamp / 30L;
            CryptoService fixed = new CryptoService(
                    Clock.fixed(Instant.ofEpochSecond(timestamp), ZoneOffset.UTC));
            // An absent timestamp falls back to the clock, so the vector is exercised both ways.
            TotpResponse fromClock = fixed.totp(
                    new TotpRequest("GENERATE", TOTP_RFC_SECRET, "SHA1", 8, 30, 1, null, null));
            assertThat(fromClock.code()).as("code at T=" + timestamp).isEqualTo(vector[1]);
            assertThat(fromClock.counter()).as("counter at T=" + timestamp).isEqualTo(expectedCounter);
            assertThat(fromClock.timestampEpochSeconds()).isEqualTo(timestamp);
            assertThat(fromClock.action()).isEqualTo("GENERATE");
            assertThat(fromClock.algorithm()).isEqualTo("HmacSHA1");
            assertThat(fromClock.digits()).isEqualTo(8);
            assertThat(fromClock.periodSeconds()).isEqualTo(30);
            assertThat(fromClock.valid()).isTrue();
            assertThat(fromClock.matchedOffsetStep()).isNull();
            assertThat(fromClock.matchedCounter()).isNull();

            TotpResponse explicit = fixed.totp(
                    new TotpRequest("GENERATE", TOTP_RFC_SECRET, "SHA1", 8, 30, 1, timestamp, null));
            assertThat(explicit).isEqualTo(fromClock);
        }

        // The 6-digit default truncates the same counter rather than re-deriving it.
        CryptoService fixed = new CryptoService(
                Clock.fixed(Instant.ofEpochSecond(1234567890L), ZoneOffset.UTC));
        TotpResponse sixDigits = fixed.totp(
                new TotpRequest("GENERATE", TOTP_RFC_SECRET, null, null, null, null, null, null));
        assertThat(sixDigits.code()).isEqualTo("005924").as("89005924 mod 10^6");
        assertThat(sixDigits.digits()).isEqualTo(6);
        assertThat(sixDigits.counter()).isEqualTo(41152263L);
    }

    @Test
    @DisplayName("totp - should verify inside the window and reject a code two periods away")
    void shouldVerifyInsideWindowAndRejectTwoPeriodsAway() {
        long now = 1234567890L;
        CryptoService fixed = new CryptoService(Clock.fixed(Instant.ofEpochSecond(now), ZoneOffset.UTC));
        long counter = now / 30L;

        TotpResponse current = fixed.totp(
                new TotpRequest("GENERATE", TOTP_RFC_SECRET, "SHA1", 8, 30, 1, null, null));
        assertThat(current.code()).isEqualTo("89005924");
        assertThat(current.counter()).isEqualTo(counter);

        // A code from counter+1 verifies at offset +1 under the default window.
        TotpResponse next = fixed.totp(new TotpRequest(
                "GENERATE", TOTP_RFC_SECRET, "SHA1", 8, 30, 1, now + 30L, null));
        TotpResponse nextVerified = fixed.totp(
                new TotpRequest("VERIFY", TOTP_RFC_SECRET, "SHA1", 8, 30, 1, null, next.code()));
        assertThat(nextVerified.valid()).isTrue();
        assertThat(nextVerified.matchedOffsetStep()).isEqualTo(1);
        assertThat(nextVerified.matchedCounter()).isEqualTo(counter + 1);
        assertThat(nextVerified.counter()).isEqualTo(counter);
        assertThat(nextVerified.matchedCounter())
                .isEqualTo(nextVerified.counter() + nextVerified.matchedOffsetStep());

        // The current step wins over its neighbours.
        TotpResponse currentVerified = fixed.totp(
                new TotpRequest("VERIFY", TOTP_RFC_SECRET, "SHA1", 8, 30, 1, null, current.code()));
        assertThat(currentVerified.valid()).isTrue();
        assertThat(currentVerified.matchedOffsetStep()).isEqualTo(0);
        assertThat(currentVerified.matchedCounter()).isEqualTo(counter);

        // A code two periods ahead is outside windowSteps=1: a well-formed mismatch, never an error.
        TotpResponse twoAhead = fixed.totp(new TotpRequest(
                "GENERATE", TOTP_RFC_SECRET, "SHA1", 8, 30, 1, now + 60L, null));
        TotpResponse rejected = fixed.totp(
                new TotpRequest("VERIFY", TOTP_RFC_SECRET, "SHA1", 8, 30, 1, null, twoAhead.code()));
        assertThat(rejected.valid()).isFalse();
        assertThat(rejected.matchedOffsetStep()).isNull();
        assertThat(rejected.matchedCounter()).isNull();
        assertThat(rejected.code()).isNull();
        assertThat(rejected.action()).isEqualTo("VERIFY");

        // Widening the window to 2 accepts the same code at offset +2.
        TotpResponse wider = fixed.totp(
                new TotpRequest("VERIFY", TOTP_RFC_SECRET, "SHA1", 8, 30, 2, null, twoAhead.code()));
        assertThat(wider.valid()).isTrue();
        assertThat(wider.matchedOffsetStep()).isEqualTo(2);
        assertThat(wider.matchedCounter()).isEqualTo(counter + 2);

        // windowSteps=0 accepts only the current step.
        TotpResponse zeroWindow = fixed.totp(
                new TotpRequest("VERIFY", TOTP_RFC_SECRET, "SHA1", 8, 30, 0, null, next.code()));
        assertThat(zeroWindow.valid()).isFalse();
        assertThat(fixed.totp(new TotpRequest(
                "VERIFY", TOTP_RFC_SECRET, "SHA1", 8, 30, 0, null, current.code())).valid()).isTrue();

        // A well-formed wrong code is a verdict, not a fault; a malformed one is a caller fault.
        TotpResponse wrong = fixed.totp(
                new TotpRequest("VERIFY", TOTP_RFC_SECRET, "SHA1", 8, 30, 1, null, "00000000"));
        assertThat(wrong.valid()).isFalse();
        assertThatThrownBy(() -> fixed.totp(
                new TotpRequest("VERIFY", TOTP_RFC_SECRET, "SHA1", 8, 30, 1, null, "1234")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("code must be exactly 8 digits");
        assertThatThrownBy(() -> fixed.totp(
                new TotpRequest("VERIFY", TOTP_RFC_SECRET, "SHA1", 8, 30, 1, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("code must be exactly");
    }

    @Test
    @DisplayName("totp - should decode Base32 as raw bytes without changing the base32 endpoint")
    void shouldDecodeBase32AsBytesWithoutChangingTheEndpoint() {
        // 0xFF 0xFE 0x01 is a well-formed Base32 body whose bytes are not valid UTF-8, so the
        // /crypto/base32 DECODE contract keeps rejecting it while TOTP keeps the raw key bytes.
        String binarySecret = "777AC===";
        assertThatThrownBy(() -> cryptoService.base32(new Base32Request("DECODE", binarySecret)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("invalid UTF-8");

        // The code is an HMAC-SHA1 over the raw key bytes FF FE 01 at counter 1234567890/30.
        assertThat(cryptoService.totp(new TotpRequest(
                "GENERATE", binarySecret, "SHA1", 6, 30, 1, 1234567890L, null)).code())
                .isEqualTo("956440");

        // Any algorithm and digit count stay binary-safe.
        assertThat(cryptoService.totp(new TotpRequest(
                "GENERATE", binarySecret, "SHA256", 8, 30, 1, 1234567890L, null)).code())
                .hasSize(8)
                .isNotEqualTo("956440");

        // The endpoint's own tolerance and rejections are untouched by the split.
        assertThat(cryptoService.base32(new Base32Request("DECODE", "MZXW6YTBOI======")))
                .isEqualTo(new Base32Response("DECODE", "foobar"));
        assertThat(cryptoService.base32(new Base32Request("DECODE", "mzxw6ytboi")).result())
                .isEqualTo("foobar");
        assertThatThrownBy(() -> cryptoService.base32(new Base32Request("DECODE", "MZXW6YT==")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid Base32 content");
        assertThatThrownBy(() -> cryptoService.base32(new Base32Request("DECODE", "MZXW6Y")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid Base32 content");
        assertThatThrownBy(() -> cryptoService.base32(new Base32Request("DECODE", "MZXW6YR=")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid Base32 content");
        assertThatThrownBy(() -> cryptoService.base32(new Base32Request("DECODE", "MZXW6Y!=")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid Base32 content");
    }

    @Test
    @DisplayName("totp - should reject out-of-range inputs supplied directly to the service")
    void shouldBoundTotpInputsInTheService() {
        assertThatThrownBy(() -> cryptoService.totp(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("request is required");
        assertThatThrownBy(() -> cryptoService.totp(new TotpRequest(
                "SIGN", TOTP_RFC_SECRET, null, null, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid action");
        assertThatThrownBy(() -> cryptoService.totp(new TotpRequest(
                "GENERATE", "   ", null, null, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("secret is required");
        assertThatThrownBy(() -> cryptoService.totp(new TotpRequest(
                "GENERATE", "A".repeat(513), null, null, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at most 512 characters");
        assertThatThrownBy(() -> cryptoService.totp(new TotpRequest(
                "GENERATE", "not-base32!!", null, null, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid Base32 content");
        assertThatThrownBy(() -> cryptoService.totp(new TotpRequest(
                "GENERATE", "====", null, null, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("incorrect padding");
        assertThatThrownBy(() -> cryptoService.totp(new TotpRequest(
                "GENERATE", TOTP_RFC_SECRET, "MD5", null, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported TOTP algorithm");
        assertThatThrownBy(() -> cryptoService.totp(new TotpRequest(
                "GENERATE", TOTP_RFC_SECRET, null, 5, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("digits must be between 6 and 8");
        assertThatThrownBy(() -> cryptoService.totp(new TotpRequest(
                "GENERATE", TOTP_RFC_SECRET, null, null, 0, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("periodSeconds must be between 1 and 300");
        assertThatThrownBy(() -> cryptoService.totp(new TotpRequest(
                "GENERATE", TOTP_RFC_SECRET, null, null, null, 11, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("windowSteps must be between 0 and 10");
        assertThatThrownBy(() -> cryptoService.totp(new TotpRequest(
                "GENERATE", TOTP_RFC_SECRET, null, null, null, null, -1L, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("timestampEpochSeconds must be non-negative");
    }
    private static final String UUID_V5_NAMESPACE_DNS = "6ba7b810-9dad-11d1-80b4-00c04fd430c8";

    @Test
    @DisplayName("generateUuidV5 - should match the RFC 9562 DNS-namespace vector")
    void uuidV5ShouldMatchRfc9562DnsVector() {
        UuidV5Response result = cryptoService.generateUuidV5(
                new UuidV5Request(UUID_V5_NAMESPACE_DNS, "www.example.com"));

        assertThat(result.canonical()).isEqualTo("2ed6657d-e927-568b-95e1-2665a8aea6a2");
        assertThat(result.compact()).isEqualTo("2ed6657de927568b95e12665a8aea6a2");
        assertThat(result.version()).isEqualTo("V5");
    }

    @Test
    @DisplayName("generateUuidV5 - should be deterministic and carry version 5 plus RFC 4122 variant bits")
    void uuidV5ShouldBeDeterministicAndSensitiveToNameAndNamespace() {
        UuidV5Request request = new UuidV5Request(UUID_V5_NAMESPACE_DNS, "www.example.com");
        UuidV5Response first = cryptoService.generateUuidV5(request);
        UuidV5Response second = cryptoService.generateUuidV5(
                new UuidV5Request(UUID_V5_NAMESPACE_DNS, "www.example.com"));

        assertThat(second).isEqualTo(first);
        assertThat(first.canonical()).hasSize(36);
        assertThat(first.compact()).hasSize(32).isEqualTo(first.canonical().replace("-", ""));
        // version nibble and variant nibble read straight out of the canonical form
        assertThat(first.canonical().charAt(14)).isEqualTo('5');
        assertThat(first.canonical().charAt(19)).isIn('8', '9', 'a', 'b');
    }

    @Test
    @DisplayName("generateUuidV5 - should accept compact and upper-case namespaces but change on new name")
    void uuidV5ShouldAcceptCompactAndUpperCaseNamespace() {
        UuidV5Response canonical = cryptoService.generateUuidV5(
                new UuidV5Request(UUID_V5_NAMESPACE_DNS, "www.example.com"));
        UuidV5Response compactNamespace = cryptoService.generateUuidV5(
                new UuidV5Request("6ba7b8109dad11d180b400c04fd430c8", "www.example.com"));
        UuidV5Response upperNamespace = cryptoService.generateUuidV5(
                new UuidV5Request("6BA7B810-9DAD-11D1-80B4-00C04FD430C8", "www.example.com"));
        UuidV5Response trimmedNamespace = cryptoService.generateUuidV5(
                new UuidV5Request("  " + UUID_V5_NAMESPACE_DNS + "  ", "www.example.com"));
        UuidV5Response changedName = cryptoService.generateUuidV5(
                new UuidV5Request(UUID_V5_NAMESPACE_DNS, "www.example.org"));
        UuidV5Response changedNamespace = cryptoService.generateUuidV5(
                new UuidV5Request("6ba7b811-9dad-11d1-80b4-00c04fd430c8", "www.example.com"));

        assertThat(compactNamespace).isEqualTo(canonical);
        assertThat(upperNamespace).isEqualTo(canonical);
        assertThat(trimmedNamespace).isEqualTo(canonical);
        assertThat(changedName.canonical()).isNotEqualTo(canonical.canonical());
        assertThat(changedNamespace.canonical()).isNotEqualTo(canonical.canonical());
        // the name bytes are hashed as received: whitespace is significant, not trimmed
        assertThat(cryptoService.generateUuidV5(new UuidV5Request(UUID_V5_NAMESPACE_DNS, " www.example.com"))
                .canonical()).isNotEqualTo(canonical.canonical());
    }

    @Test
    @DisplayName("generateUuidV5 - should reject malformed namespace, blank name and overlong name")
    void uuidV5ShouldRejectMalformedNamespaceBlankAndOverlongName() {
        assertThatThrownBy(() -> cryptoService.generateUuidV5(
                new UuidV5Request("not-a-uuid", "www.example.com")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("namespace");
        assertThatThrownBy(() -> cryptoService.generateUuidV5(
                new UuidV5Request("6ba7b810-9dad-11d1-80b4-00c04fd430c", "www.example.com")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("namespace");
        assertThatThrownBy(() -> cryptoService.generateUuidV5(
                new UuidV5Request(UUID_V5_NAMESPACE_DNS, "   ")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("name");
        assertThatThrownBy(() -> cryptoService.generateUuidV5(
                new UuidV5Request(UUID_V5_NAMESPACE_DNS, "a".repeat(8193))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("8192");
        // exactly 8192 characters is inside the bound
        assertThat(cryptoService.generateUuidV5(
                new UuidV5Request(UUID_V5_NAMESPACE_DNS, "a".repeat(8192))).version()).isEqualTo("V5");
    }

    private static final String UUID_V3_NAMESPACE_DNS = "6ba7b810-9dad-11d1-80b4-00c04fd430c8";
    private static final String UUID_V3_DNS_CANONICAL = "5df41881-3aed-3515-88a7-2f4a814cf09e";
    private static final String UUID_V3_DNS_COMPACT = "5df418813aed351588a72f4a814cf09e";

    @Test
    @DisplayName("generateUuidV3 - should match the RFC 9562 v3 DNS-namespace vector")
    void uuidV3ShouldMatchRfc9562Vector() {
        UuidV3Response result = cryptoService.generateUuidV3(
                new UuidV3Request(UUID_V3_NAMESPACE_DNS, "www.example.com"));

        assertThat(result.canonical()).isEqualTo(UUID_V3_DNS_CANONICAL);
        assertThat(result.compact()).isEqualTo(UUID_V3_DNS_COMPACT);
        assertThat(result.version()).isEqualTo("V3");
    }

    @Test
    @DisplayName("generateUuidV3 - should be deterministic, namespace-form invariant and sensitive to name")
    void uuidV3ShouldBeDeterministicAndNamespaceFormInvariant() {
        UuidV3Response canonical = cryptoService.generateUuidV3(
                new UuidV3Request(UUID_V3_NAMESPACE_DNS, "www.example.com"));
        UuidV3Response repeat = cryptoService.generateUuidV3(
                new UuidV3Request(UUID_V3_NAMESPACE_DNS, "www.example.com"));

        // identical inputs always yield the same identifier, with version 3 and RFC 4122 variant bits
        assertThat(repeat).isEqualTo(canonical);
        assertThat(canonical.canonical()).hasSize(36);
        assertThat(canonical.compact()).hasSize(32).isEqualTo(canonical.canonical().replace("-", ""));
        assertThat(canonical.canonical().charAt(14)).isEqualTo('3');
        assertThat(canonical.canonical().charAt(19)).isIn('8', '9', 'a', 'b');

        // canonical, compact, upper-case and whitespace-trimmed namespaces all derive the same UUID
        assertThat(cryptoService.generateUuidV3(
                new UuidV3Request("6ba7b8109dad11d180b400c04fd430c8", "www.example.com"))).isEqualTo(canonical);
        assertThat(cryptoService.generateUuidV3(
                new UuidV3Request("6BA7B810-9DAD-11D1-80B4-00C04FD430C8", "www.example.com"))).isEqualTo(canonical);
        assertThat(cryptoService.generateUuidV3(
                new UuidV3Request("  " + UUID_V3_NAMESPACE_DNS + "  ", "www.example.com"))).isEqualTo(canonical);

        // a different name or namespace derives a different UUID
        assertThat(cryptoService.generateUuidV3(
                new UuidV3Request(UUID_V3_NAMESPACE_DNS, "www.example.org")).canonical())
                .isNotEqualTo(canonical.canonical());
        assertThat(cryptoService.generateUuidV3(
                new UuidV3Request("6ba7b811-9dad-11d1-80b4-00c04fd430c8", "www.example.com")).canonical())
                .isNotEqualTo(canonical.canonical());

        // the name is hashed as received: trailing whitespace is significant, never trimmed
        assertThat(cryptoService.generateUuidV3(
                new UuidV3Request(UUID_V3_NAMESPACE_DNS, "www.example.com ")).canonical())
                .isNotEqualTo(canonical.canonical());
    }

    // --- pbkdf2 --------------------------------------------------------------------------------

    /**
     * RFC 7914 / RFC 6070-style published vectors: SHA-256 `password`/`salt` at 1, 2 and 4096 iterations
     * plus the SHA-512 vector at 64 bytes. Cross-checked against an independent PBKDF2 implementation.
     */
    @Test
    @DisplayName("pbkdf2 - should match the published PBKDF2-HMAC-SHA256 vectors")
    void pbkdf2ShouldMatchRfcSha256Vector() {
        Pbkdf2Response oneIteration = cryptoService.pbkdf2(new Pbkdf2Request("password", "salt", 1, 32, null));
        assertThat(oneIteration.derivedKeyHex())
                .isEqualTo("120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b");
        assertThat(oneIteration.algorithm()).isEqualTo("PBKDF2WithHmacSHA256");
        assertThat(oneIteration.iterations()).isEqualTo(1);
        assertThat(oneIteration.keyLengthBytes()).isEqualTo(32);
        assertThat(oneIteration.derivedKeyHex()).hasSize(64);

        assertThat(cryptoService.pbkdf2(new Pbkdf2Request("password", "salt", 2, 32, "SHA-256")).derivedKeyHex())
                .isEqualTo("ae4d0c95af6b46d32d0adff928f06dd02a303f8ef3c251dfd6e2d85a95474c43");
        assertThat(cryptoService.pbkdf2(new Pbkdf2Request("password", "salt", 4096, 32, "sha-256")).derivedKeyHex())
                .isEqualTo("c5e478d59288c841aa530db6845c4c8d962893a001ce4e11a4963873aa98134a");
    }

    @Test
    @DisplayName("pbkdf2 - should match the SHA-512 vector, echo the JCE algorithm and be deterministic")
    void pbkdf2ShouldMatchSha512VectorAndBeDeterministic() {
        Pbkdf2Response sha512 = cryptoService.pbkdf2(new Pbkdf2Request("password", "salt", 1, 64, "SHA-512"));
        assertThat(sha512.derivedKeyHex()).isEqualTo("867f70cf1ade02cff3752599a3a53dc4af34c7a669815ae5d513554e1c8cf252"
                + "c02d470a285a0501bad999bfe943c08f050235d7d68b1da55e63f73b60a57fce");
        assertThat(sha512.algorithm()).isEqualTo("PBKDF2WithHmacSHA512");
        assertThat(sha512.keyLengthBytes()).isEqualTo(64);
        assertThat(sha512.derivedKeyHex()).hasSize(128);

        // same algorithm reached through a differently-cased / padded alias
        assertThat(cryptoService.pbkdf2(new Pbkdf2Request("password", "salt", 1, 64, " sha-512 ")).derivedKeyHex())
                .isEqualTo(sha512.derivedKeyHex());
        // identical requests reproduce identical output
        assertThat(cryptoService.pbkdf2(new Pbkdf2Request("password", "salt", 1, 64, "SHA-512")))
                .isEqualTo(sha512);
        // PBKDF2 truncation: a 32-byte key is the first half of the 64-byte key, while the PRF still matters
        assertThat(cryptoService.pbkdf2(new Pbkdf2Request("password", "salt", 1, 32, "SHA-512")).derivedKeyHex())
                .isEqualTo(sha512.derivedKeyHex().substring(0, 64));
        assertThat(cryptoService.pbkdf2(new Pbkdf2Request("password", "salt", 1, 32, null)).derivedKeyHex())
                .isNotEqualTo(cryptoService.pbkdf2(new Pbkdf2Request("password", "salt", 1, 32, "SHA-512"))
                        .derivedKeyHex());
    }

    @Test
    @DisplayName("pbkdf2 - should derive Unicode password and salt as UTF-8 bytes")
    void pbkdf2ShouldHandleUnicodePasswordAndSalt() {
        // unicode written with escapes so the vector does not depend on the source-file encoding
        Pbkdf2Request request = new Pbkdf2Request("p\u00e4ssw\u00f6rd", "s\u00e4lt-\uD83E\uDDF9", 1000, 32, "SHA-256");
        Pbkdf2Response first = cryptoService.pbkdf2(request);
        assertThat(first.derivedKeyHex()).isEqualTo("fd7b1fdd4c9787ad19467df2f1020729ddaf944401be59fd0904413d6f53d628");
        assertThat(first.derivedKeyHex()).isEqualTo(cryptoService.pbkdf2(request).derivedKeyHex());
        // a one-character salt change changes the whole key
        assertThat(cryptoService.pbkdf2(new Pbkdf2Request("p\u00e4ssw\u00f6rd", "salt-\uD83E\uDDF9", 1000, 32, "SHA-256"))
                .derivedKeyHex()).isNotEqualTo(first.derivedKeyHex());
    }

    /**
     * Counts how often the production derivation path asks the JCE for a factory, so the negative test can
     * prove that a rejected request never creates one. The flag is observable only because every
     * derivation goes through {@link CryptoService#factoryFor(String)}.
     */
    private static final class FactoryCountingCryptoService extends CryptoService {

        private final AtomicInteger factoryCalls = new AtomicInteger();

        @Override
        protected SecretKeyFactory factoryFor(String jceAlgorithm) throws NoSuchAlgorithmException {
            factoryCalls.incrementAndGet();
            return super.factoryFor(jceAlgorithm);
        }

        int factoryCalls() {
            return factoryCalls.get();
        }
    }

    @Test
    @DisplayName("pbkdf2 - should reject out-of-bounds input before the JCE factory is reached")
    void pbkdf2ShouldRejectOutOfBoundsWithoutDeriving() {
        // Every guard throws IllegalArgumentException from the validation block, before a
        // SecretKeyFactory/PBEKeySpec exists. The counting subclass makes that observable: if a guard ran
        // after the factory lookup — or if an unsupported algorithm were handed to the JCE, which would
        // surface as NoSuchAlgorithmException/IllegalStateException instead — factoryCalls() would not stay
        // zero below.
        FactoryCountingCryptoService cryptoService = new FactoryCountingCryptoService();
        assertThatThrownBy(() -> cryptoService.pbkdf2(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("request is required");
        assertThatThrownBy(() -> cryptoService.pbkdf2(new Pbkdf2Request(null, "salt", 1, 32, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("password is required");
        assertThatThrownBy(() -> cryptoService.pbkdf2(new Pbkdf2Request("  ", "salt", 1, 32, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("password is required");
        assertThatThrownBy(() -> cryptoService.pbkdf2(new Pbkdf2Request("password", "", 1, 32, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("salt is required");
        assertThatThrownBy(() -> cryptoService.pbkdf2(new Pbkdf2Request("a".repeat(8193), "salt", 1, 32, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("password must be at most 8192 characters");
        assertThatThrownBy(() -> cryptoService.pbkdf2(new Pbkdf2Request("password", "a".repeat(8193), 1, 32, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("salt must be at most 8192 characters");
        assertThatThrownBy(() -> cryptoService.pbkdf2(new Pbkdf2Request("password", "salt", null, 32, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("iterations must be between 1 and 1000000");
        assertThatThrownBy(() -> cryptoService.pbkdf2(new Pbkdf2Request("password", "salt", 0, 32, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("iterations must be between 1 and 1000000");
        assertThatThrownBy(() -> cryptoService.pbkdf2(new Pbkdf2Request("password", "salt", 1000001, 32, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("iterations must be between 1 and 1000000");
        assertThatThrownBy(() -> cryptoService.pbkdf2(new Pbkdf2Request("password", "salt", 1, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("keyLengthBytes must be between 16 and 128");
        assertThatThrownBy(() -> cryptoService.pbkdf2(new Pbkdf2Request("password", "salt", 1, 15, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("keyLengthBytes must be between 16 and 128");
        assertThatThrownBy(() -> cryptoService.pbkdf2(new Pbkdf2Request("password", "salt", 1, 129, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("keyLengthBytes must be between 16 and 128");
        assertThatThrownBy(() -> cryptoService.pbkdf2(new Pbkdf2Request("password", "salt", 1, 32, "MD5")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("algorithm must be SHA-256 or SHA-512");
        assertThatThrownBy(() -> cryptoService.pbkdf2(new Pbkdf2Request("password", "salt", 1, 32, "PBKDF2WithHmacSHA1")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("algorithm must be SHA-256 or SHA-512");

        // Not one rejection above reached the factory: no SecretKeyFactory was ever requested, so nothing was
        // derived and nothing could have leaked a key.
        assertThat(cryptoService.factoryCalls()).isZero();
        // The counter is live, so the zero above is evidence and not a dead flag: an accepted request asks the
        // JCE exactly once.
        cryptoService.pbkdf2(new Pbkdf2Request("password", "salt", 1, 32, null));
        assertThat(cryptoService.factoryCalls()).isEqualTo(1);
        // a blank-but-present algorithm is not a whitelist entry, so the service falls back to SHA-256 exactly
        // like an omitted one (the HTTP boundary already rejects "" through @Pattern)
        assertThat(cryptoService.pbkdf2(new Pbkdf2Request("password", "salt", 1, 32, "   ")).algorithm())
                .isEqualTo("PBKDF2WithHmacSHA256");

        // the boundary values themselves are inside the contract
        assertThat(cryptoService.pbkdf2(new Pbkdf2Request("a".repeat(8192), "a".repeat(8192), 1, 16, "SHA-256"))
                .derivedKeyHex()).hasSize(32);
        assertThat(cryptoService.pbkdf2(new Pbkdf2Request("password", "salt", 1, 128, "SHA-256"))
                .derivedKeyHex()).hasSize(256);
    }

    @Test
    @DisplayName("shouldDefaultRandomToSixteenHexBytes")
    void shouldDefaultRandomToSixteenHexBytes() {
        // null, empty and whitespace-only encodings all fall back to HEX
        for (String encoding : new String[] {null, "", "   "}) {
            RandomResponse result = cryptoService.random(16, encoding);

            assertThat(result.encoding()).isEqualTo("HEX");
            assertThat(result.length()).isEqualTo(16);
            assertThat(result.value()).hasSize(32).matches("^[0-9A-F]{32}$");
        }
    }

    @Test
    @DisplayName("shouldRenderRandomInEachEncodingAtExplicitLength")
    void shouldRenderRandomInEachEncodingAtExplicitLength() {
        for (String encoding : List.of("HEX", "BASE64", "BASE64URL")) {
            RandomResponse result = cryptoService.random(32, encoding);

            assertThat(result.encoding()).isEqualTo(encoding);
            assertThat(result.length()).isEqualTo(32);
            switch (encoding) {
                case "HEX" -> assertThat(result.value()).hasSize(64).matches("^[0-9A-F]{64}$");
                case "BASE64" -> {
                    assertThat(result.value()).hasSize(44);
                    assertThat(Base64.getDecoder().decode(result.value())).hasSize(32);
                }
                default -> {
                    // URL-safe, unpadded: 32 bytes -> 43 chars, no '=' and no '+' or '/'
                    assertThat(result.value()).hasSize(43)
                            .doesNotContain("=")
                            .matches("^[A-Za-z0-9_-]+$");
                    assertThat(Base64.getUrlDecoder().decode(result.value())).hasSize(32);
                }
            }
        }
    }

    @Test
    @DisplayName("shouldAcceptRandomLengthBoundaries")
    void shouldAcceptRandomLengthBoundaries() {
        assertThat(cryptoService.random(1, "HEX").value()).hasSize(2);
        assertThat(cryptoService.random(1024, "HEX").value()).hasSize(2048);
        assertThat(cryptoService.random(1024, "BASE64").value()).hasSize(1368);
        assertThat(cryptoService.random(1024, "BASE64URL").value()).hasSize(1366);
    }

    @Test
    @DisplayName("shouldRejectRandomLengthOutsideBounds")
    void shouldRejectRandomLengthOutsideBounds() {
        assertThatThrownBy(() -> cryptoService.random(0, "HEX"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("length must be between 1 and 1024");
        assertThatThrownBy(() -> cryptoService.random(-1, "HEX"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("length must be between 1 and 1024");
        assertThatThrownBy(() -> cryptoService.random(1025, "HEX"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("length must be between 1 and 1024");
    }

    @Test
    @DisplayName("shouldRejectUnknownRandomEncodingCaseInsensitively")
    void shouldRejectUnknownRandomEncodingCaseInsensitively() {
        for (String encoding : List.of("BASE32", "BASE58", "RAW", "HEX64", "UUID")) {
            assertThatThrownBy(() -> cryptoService.random(16, encoding))
                    .as("encoding %s", encoding)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Unsupported random encoding: expected HEX, BASE64 or BASE64URL");
        }
        // the published tokens themselves are accepted case-insensitively and echoed canonically
        assertThat(cryptoService.random(16, "hex").encoding()).isEqualTo("HEX");
        assertThat(cryptoService.random(16, "base64").encoding()).isEqualTo("BASE64");
        assertThat(cryptoService.random(16, "Base64Url").encoding()).isEqualTo("BASE64URL");
        // surrounding whitespace is trimmed before normalisation (plan 4.2 order 2)
        assertThat(cryptoService.random(16, " hex ").encoding()).isEqualTo("HEX");
        assertThat(cryptoService.random(16, "  ").encoding()).isEqualTo("HEX");
    }

    @Test
    @DisplayName("shouldNotRepeatRandomValues")
    void shouldNotRepeatRandomValues() {
        Set<String> values = new LinkedHashSet<>();
        for (int i = 0; i < 64; i++) {
            values.add(cryptoService.random(16, "HEX").value());
        }
        assertThat(values).hasSize(64);
    }

    // --- RFC 9285 Base45 (UTILTOOLS-220) ------------------------------------------------------

    /** The RFC 9285 alphabet, spelled out independently of the service constant. */
    private static final String BASE45_TEST_ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ $%*+-./:";

    /**
     * Independent reference encoder written straight from the RFC 9285 contract: UTF-8 bytes in 2-byte
     * big-endian groups, three least-significant-first base-45 digits per full group, two digits for a final
     * single byte, so {@code 3 * (n / 2) + 2 * (n % 2)} characters out.
     */
    private static String referenceBase45Encode(byte[] payload) {
        StringBuilder encoded = new StringBuilder();
        int offset = 0;
        while (offset + 2 <= payload.length) {
            int group = ((payload[offset] & 0xFF) << 8) | (payload[offset + 1] & 0xFF);
            int low = group % 45;
            int middle = (group / 45) % 45;
            int high = group / (45 * 45);
            encoded.append(BASE45_TEST_ALPHABET.charAt(low))
                    .append(BASE45_TEST_ALPHABET.charAt(middle))
                    .append(BASE45_TEST_ALPHABET.charAt(high));
            offset += 2;
        }
        if (offset < payload.length) {
            int group = payload[offset] & 0xFF;
            encoded.append(BASE45_TEST_ALPHABET.charAt(group % 45))
                    .append(BASE45_TEST_ALPHABET.charAt(group / 45));
        }
        return encoded.toString();
    }

    @Test
    @DisplayName("base45 - should encode and decode the known RFC 9285 vectors")
    void base45ShouldEncodeAndDecodeKnownVectors() {
        assertThat(cryptoService.base45(new Base45Request("ENCODE", "Hello!!")).result())
                .isEqualTo("%69 VD92EX0");
        assertThat(cryptoService.base45(new Base45Request("ENCODE", "base-45")).result())
                .isEqualTo("UJCLQE7W581");
        assertThat(cryptoService.base45(new Base45Request("ENCODE", "ietf!")).result())
                .isEqualTo("QED8WEX0");
        assertThat(cryptoService.base45(new Base45Request("encode", "Hello!!")))
                .isEqualTo(new Base45Response("ENCODE", "%69 VD92EX0"));
        assertThat(cryptoService.base45(new Base45Request("DECODE", "%69 VD92EX0")))
                .isEqualTo(new Base45Response("DECODE", "Hello!!"));
        assertThat(cryptoService.base45(new Base45Request("decode", "UJCLQE7W581")).result())
                .isEqualTo("base-45");
        assertThat(cryptoService.base45(new Base45Request("DECODE", "QED8WEX0")).result())
                .isEqualTo("ietf!");
    }

    @Test
    @DisplayName("base45 - should round-trip full and partial groups with 3*(n/2)+2*(n%2) characters")
    void base45ShouldRoundTripFullAndPartialGroups() {
        String[] samples = {
                "", "a", "ab", "abc", "abcd", "abcde", "abcdef", "abcdefg", "f", "fo", "foo", "foobar",
                "Hello!!", "The quick brown fox jumps over the lazy dog"};
        for (String sample : samples) {
            byte[] bytes = sample.getBytes(StandardCharsets.UTF_8);
            String encoded = cryptoService.base45(new Base45Request("ENCODE", sample)).result();
            assertThat(encoded).as("encoded %s", sample)
                    .hasSize(3 * (bytes.length / 2) + 2 * (bytes.length % 2));
            assertThat(encoded).as("reference encode of %s", sample).isEqualTo(referenceBase45Encode(bytes));
            assertThat(cryptoService.base45(new Base45Request("DECODE", encoded)).result())
                    .as("decode(encode(%s))", sample)
                    .isEqualTo(sample);
        }
        // Every byte length 0..7 with a 2-byte UTF-8 payload in the mix, so the tail group carries a
        // continuation byte as well as ASCII.
        for (int length = 0; length <= 7; length++) {
            String sample = "\u00e9".repeat(length / 2) + "x".repeat(length % 2);
            byte[] bytes = sample.getBytes(StandardCharsets.UTF_8);
            String encoded = cryptoService.base45(new Base45Request("ENCODE", sample)).result();
            assertThat(encoded).hasSize(3 * (bytes.length / 2) + 2 * (bytes.length % 2));
            assertThat(encoded).isEqualTo(referenceBase45Encode(bytes));
            assertThat(cryptoService.base45(new Base45Request("DECODE", encoded)).result()).isEqualTo(sample);
        }
    }

    @Test
    @DisplayName("base45 - should round-trip empty and Unicode payloads")
    void base45ShouldRoundTripEmptyAndUnicode() {
        assertThat(cryptoService.base45(new Base45Request("ENCODE", "")).result()).isEmpty();
        assertThat(cryptoService.base45(new Base45Request("DECODE", "")).result()).isEmpty();

        for (String sample : List.of("sn\u2603wman \u20ac", "\ud83d\ude80 rocket", "Gr\u00fc\u00dfe",
                "\u65e5\u672c\u8a9e", " caf\u00e9 ", "\u00e9", "\u00e9\u00e9\u00e9", "\ud83d\ude80\ud83c\udf1f")) {
            String encoded = cryptoService.base45(new Base45Request("ENCODE", sample)).result();
            byte[] bytes = sample.getBytes(StandardCharsets.UTF_8);
            assertThat(encoded).isEqualTo(referenceBase45Encode(bytes));
            assertThat(cryptoService.base45(new Base45Request("DECODE", encoded)).result())
                    .as("decode(encode(%s))", sample)
                    .isEqualTo(sample);
        }
    }

    @Test
    @DisplayName("base45 - should enforce the 8192-character content cap")
    void base45ShouldEnforceSizeCap() {
        String atCap = "a".repeat(8192);
        String encoded = cryptoService.base45(new Base45Request("ENCODE", atCap)).result();
        assertThat(encoded).hasSize(3 * (8192 / 2));

        // The cap bounds content characters, so a decode round-trip must stay inside it: the first 8190
        // encoded characters (the largest multiple of 3 below the cap) decode back to 5460 ASCII bytes.
        assertThat(cryptoService.base45(new Base45Request("DECODE", encoded.substring(0, 8190))).result())
                .isEqualTo("a".repeat(5460));

        assertThatThrownBy(() -> cryptoService.base45(new Base45Request("ENCODE", "a".repeat(8193))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content must be at most 8192 characters");
        assertThatThrownBy(() -> cryptoService.base45(new Base45Request("DECODE", "0".repeat(8193))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content must be at most 8192 characters");
        // The cap is on content characters, not on the encoded result: 4096 astral code points are 8192
        // characters but 16,384 UTF-8 bytes, so the encoded payload is 3 * 8192 = 24,576 characters.
        String emoji = "\ud83d\ude80".repeat(4096);
        assertThat(emoji).hasSize(8192);
        assertThat(cryptoService.base45(new Base45Request("ENCODE", emoji)).result())
                .hasSize(3 * (8192 * 2 / 2));
    }

    @Test
    @DisplayName("base45 - should reject off-alphabet, bad length, out-of-range groups and non-UTF-8")
    void base45ShouldRejectInvalidAlphabetAndLengthAndUtf8() {
        // Lowercase letters are outside the case-sensitive RFC 9285 alphabet.
        assertThatThrownBy(() -> cryptoService.base45(new Base45Request("DECODE", "abc")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content contains a character outside the RFC 9285 Base45 alphabet: a");
        // ';' sits next to ':' in ASCII but is not in the alphabet, and a non-ASCII character is rejected too.
        assertThatThrownBy(() -> cryptoService.base45(new Base45Request("DECODE", "00;")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content contains a character outside the RFC 9285 Base45 alphabet: ;");
        assertThatThrownBy(() -> cryptoService.base45(new Base45Request("DECODE", "00\u00e9")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content contains a character outside the RFC 9285 Base45 alphabet: ");

        // 3k+1 characters cannot be produced by the encoder.
        assertThatThrownBy(() -> cryptoService.base45(new Base45Request("DECODE", "0000")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content is not a valid RFC 9285 Base45 length: ");

        // ":::" folds to 44 + 45*44 + 2025*44 = 91,124, above the 0xFFFF a 3-character group can represent.
        assertThatThrownBy(() -> cryptoService.base45(new Base45Request("DECODE", ":::")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Base45 group is out of range: :::");

        // "::" folds to 44 + 45*44 = 2,024, above the 0xFF a 2-character tail can represent.
        assertThatThrownBy(() -> cryptoService.base45(new Base45Request("DECODE", "::")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Base45 final group is out of range: ::");

        // "F5" is the encoding of the single byte 0xF0, which is not well-formed UTF-8.
        assertThatThrownBy(() -> cryptoService.base45(new Base45Request("DECODE", "F5")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content decodes to bytes that are not valid UTF-8: ");

        // Direct-caller guards: blank action, blank content, unknown action.
        assertThatThrownBy(() -> cryptoService.base45(new Base45Request("  ", "Hello!!")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("action must not be blank");
        assertThatThrownBy(() -> cryptoService.base45(new Base45Request("ENCODE", "   ")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content must not be blank");
        assertThatThrownBy(() -> cryptoService.base45(new Base45Request("ROT13", "Hello!!")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("action must be ENCODE or DECODE, got: ROT13");

        // Determinism: the codec is a pure function of (action, content).
        String encoded = cryptoService.base45(new Base45Request("ENCODE", "determinism \u2603")).result();
        for (int i = 0; i < 5; i++) {
            assertThat(cryptoService.base45(new Base45Request("ENCODE", "determinism \u2603")).result())
                    .isEqualTo(encoded);
            assertThat(cryptoService.base45(new Base45Request("DECODE", encoded)).result())
                    .isEqualTo("determinism \u2603");
        }
    }

    // --- AES-GCM authenticated encryption (UTILTOOLS-239) --------------------------------------

    /** The single normalized authentication-failure message (REQ-04: no oracle). */
    private static final String AES_AUTH_FAILURE =
            "AES-GCM authentication failed: ciphertext, tag, IV, AAD or key is incorrect";

    /** The published AES-128-GCM vector: 16 zero key bytes, 12 zero IV bytes, 16 zero plaintext bytes. */
    private static final String AES_VECTOR_SEALED_HEX =
            "0388dace60b6a392f328c2b971b2fe78" + "ab6e47d42cec13bdf53a67b21257bddf";

    private static final String AES_KEY16 = "0123456789abcdef";
    private static final String AES_KEY24 = "0123456789abcdef01234567";
    private static final String AES_KEY32 = "0123456789abcdef0123456789abcdef";

    private static String standardBase64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static String standardBase64(String utf8) {
        return standardBase64(utf8.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("aes - should round-trip UTF-8 plaintext and AAD across 16, 24 and 32 byte keys")
    void aesGcmShouldRoundTripUtf8AcrossKeySizes() {
        record KeyCase(String keyBase64, String algorithm, int keyBits) {
        }
        List<KeyCase> keys = List.of(
                new KeyCase(standardBase64(AES_KEY16), "AES-128-GCM", 128),
                new KeyCase(standardBase64(AES_KEY24), "AES-192-GCM", 192),
                new KeyCase(standardBase64(AES_KEY32), "AES-256-GCM", 256));
        List<String> plaintexts = List.of("", "attack at dawn", "h\u00e9llo \u2603 \ud834\udd1e",
                "line1\nline2\t\u0000end");
        List<String> aads = List.of("", "header:v1", "aad \u2603 multi-byte");

        for (KeyCase key : keys) {
            for (String plaintext : plaintexts) {
                for (String aad : aads) {
                    AesEncryptResponse encrypted = cryptoService.aesEncrypt(
                            new AesEncryptRequest(plaintext, aad.isEmpty() ? null : aad, key.keyBase64(), null));

                    assertThat(encrypted.algorithm()).isEqualTo(key.algorithm());
                    assertThat(encrypted.keyBits()).isEqualTo(key.keyBits());
                    assertThat(encrypted.tagBits()).isEqualTo(128);
                    assertThat(encrypted.aadBytes()).isEqualTo(aad.getBytes(StandardCharsets.UTF_8).length);
                    byte[] iv = Base64.getDecoder().decode(encrypted.ivBase64());
                    assertThat(iv).hasSize(12);
                    // the sealed payload is the ciphertext followed by the 16-byte tag
                    byte[] sealed = Base64.getDecoder().decode(encrypted.ciphertextBase64());
                    assertThat(sealed).hasSize(plaintext.getBytes(StandardCharsets.UTF_8).length + 16);
                    // the key never leaves the service
                    assertThat(encrypted.toString()).doesNotContain(key.keyBase64());

                    AesDecryptResponse decrypted = cryptoService.aesDecrypt(new AesDecryptRequest(
                            encrypted.ciphertextBase64(), key.keyBase64(), encrypted.ivBase64(),
                            aad.isEmpty() ? null : aad));

                    assertThat(decrypted.plaintext()).isEqualTo(plaintext);
                    assertThat(decrypted.algorithm()).isEqualTo(key.algorithm());
                    assertThat(decrypted.keyBits()).isEqualTo(key.keyBits());
                    assertThat(decrypted.ivBase64()).isEqualTo(encrypted.ivBase64());
                    assertThat(decrypted.aadBytes()).isEqualTo(aad.getBytes(StandardCharsets.UTF_8).length);
                    assertThat(decrypted.toString()).doesNotContain(key.keyBase64());
                }
            }
        }
    }

    @Test
    @DisplayName("aes - should draw a fresh 12-byte IV and a different ciphertext on every encryption")
    void aesGcmShouldUseFreshIvPerEncryption() {
        String keyBase64 = standardBase64(AES_KEY16);

        AesEncryptResponse first = cryptoService.aesEncrypt(
                new AesEncryptRequest("same message", "same aad", keyBase64, null));
        AesEncryptResponse second = cryptoService.aesEncrypt(
                new AesEncryptRequest("same message", "same aad", keyBase64, null));

        assertThat(first.ivBase64()).isNotEqualTo(second.ivBase64());
        assertThat(first.ciphertextBase64()).isNotEqualTo(second.ciphertextBase64());
        assertThat(Base64.getDecoder().decode(first.ivBase64())).hasSize(12);
        assertThat(Base64.getDecoder().decode(second.ivBase64())).hasSize(12);
        // both ciphertexts still decrypt under their own IV: the freshness did not break the round-trip
        assertThat(cryptoService.aesDecrypt(new AesDecryptRequest(
                first.ciphertextBase64(), keyBase64, first.ivBase64(), "same aad")).plaintext())
                .isEqualTo("same message");
        assertThat(cryptoService.aesDecrypt(new AesDecryptRequest(
                second.ciphertextBase64(), keyBase64, second.ivBase64(), "same aad")).plaintext())
                .isEqualTo("same message");

        Set<String> ivs = new LinkedHashSet<>();
        for (int i = 0; i < 16; i++) {
            ivs.add(cryptoService.aesEncrypt(new AesEncryptRequest("nonce", null, keyBase64, null)).ivBase64());
        }
        assertThat(ivs).hasSize(16);
    }

    @Test
    @DisplayName("aes - should decrypt the published AES-128-GCM all-zero vector")
    void aesGcmShouldDecryptKnownExternalVector() {
        byte[] sealed = HexFormat.of().parseHex(AES_VECTOR_SEALED_HEX);
        String keyBase64 = standardBase64(new byte[16]);
        String ivBase64 = standardBase64(new byte[12]);

        AesDecryptResponse decrypted = cryptoService.aesDecrypt(
                new AesDecryptRequest(standardBase64(sealed), keyBase64, ivBase64, null));

        assertThat(decrypted.plaintext()).isEqualTo("\u0000".repeat(16));
        assertThat(decrypted.algorithm()).isEqualTo("AES-128-GCM");
        assertThat(decrypted.keyBits()).isEqualTo(128);
        assertThat(decrypted.ivBase64()).isEqualTo(ivBase64);
        assertThat(decrypted.aadBytes()).isZero();

        // The same 16-byte plaintext must re-encrypt to a payload that carries the published tag shape:
        // 16 ciphertext bytes plus a 16-byte tag, and it must decrypt back to the all-zero plaintext.
        AesEncryptResponse encrypted = cryptoService.aesEncrypt(
                new AesEncryptRequest("\u0000".repeat(16), null, keyBase64, null));
        assertThat(Base64.getDecoder().decode(encrypted.ciphertextBase64())).hasSize(32);
        assertThat(cryptoService.aesDecrypt(new AesDecryptRequest(
                encrypted.ciphertextBase64(), keyBase64, encrypted.ivBase64(), null)).plaintext())
                .isEqualTo("\u0000".repeat(16));

        // Dropping the last tag byte leaves a payload the vector's key must still reject.
        assertThatThrownBy(() -> cryptoService.aesDecrypt(new AesDecryptRequest(
                standardBase64(Arrays.copyOf(sealed, 31)), keyBase64, ivBase64, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(AES_AUTH_FAILURE);
        // A 15-byte payload is below the 16-byte tag floor and is refused before any cipher work.
        assertThatThrownBy(() -> cryptoService.aesDecrypt(new AesDecryptRequest(
                standardBase64(Arrays.copyOf(sealed, 15)), keyBase64, ivBase64, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("ciphertextBase64 must decode to between 16 and 8208 bytes");
    }

    @Test
    @DisplayName("aes - should reject tampered ciphertext, tag, IV, AAD and a wrong key with one message")
    void aesGcmShouldRejectTamperedCiphertextTagIvAadAndWrongKey() {
        String keyBase64 = standardBase64(AES_KEY16);
        String wrongKeyBase64 = standardBase64("fedcba9876543210");
        String plaintext = "attack at dawn";
        String aad = "context-A";

        AesEncryptResponse encrypted = cryptoService.aesEncrypt(
                new AesEncryptRequest(plaintext, aad, keyBase64, null));
        byte[] sealed = Base64.getDecoder().decode(encrypted.ciphertextBase64());
        byte[] iv = Base64.getDecoder().decode(encrypted.ivBase64());

        byte[] tamperedCiphertext = sealed.clone();
        tamperedCiphertext[0] ^= 0x01;
        byte[] tamperedTag = sealed.clone();
        tamperedTag[tamperedTag.length - 1] ^= 0x01;
        byte[] tamperedIv = iv.clone();
        tamperedIv[0] ^= 0x01;

        List<AesDecryptRequest> attempts = List.of(
                new AesDecryptRequest(standardBase64(tamperedCiphertext), keyBase64, encrypted.ivBase64(), aad),
                new AesDecryptRequest(standardBase64(tamperedTag), keyBase64, encrypted.ivBase64(), aad),
                new AesDecryptRequest(encrypted.ciphertextBase64(), keyBase64, standardBase64(tamperedIv), aad),
                new AesDecryptRequest(encrypted.ciphertextBase64(), keyBase64, encrypted.ivBase64(), "context-B"),
                new AesDecryptRequest(encrypted.ciphertextBase64(), keyBase64, encrypted.ivBase64(), null),
                new AesDecryptRequest(encrypted.ciphertextBase64(), wrongKeyBase64, encrypted.ivBase64(), aad));

        for (AesDecryptRequest attempt : attempts) {
            assertThatThrownBy(() -> cryptoService.aesDecrypt(attempt))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage(AES_AUTH_FAILURE)
                    .hasMessageNotContaining(keyBase64)
                    .hasMessageNotContaining(wrongKeyBase64)
                    .hasMessageNotContaining(plaintext)
                    .hasMessageNotContaining(encrypted.ciphertextBase64());
        }
    }

    @Test
    @DisplayName("aes - should reject malformed Base64 and wrong key, IV and ciphertext lengths")
    void aesGcmShouldRejectMalformedBase64WrongKeyAndIvLengths() {
        String keyBase64 = standardBase64(AES_KEY16);
        AesEncryptResponse encrypted = cryptoService.aesEncrypt(
                new AesEncryptRequest("payload", null, keyBase64, null));
        String ciphertextBase64 = encrypted.ciphertextBase64();
        String ivBase64 = encrypted.ivBase64();

        // Malformed standard Base64 names the offending field and nothing else — the URL-safe alphabet and
        // any non-alphabet character are refused by the strict RFC 4648 decoder.
        for (String malformed : List.of("not base64!!", "abcd-_12", "%%%%")) {
            assertThatThrownBy(() -> cryptoService.aesDecrypt(
                    new AesDecryptRequest(malformed, keyBase64, ivBase64, null)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("ciphertextBase64 is not valid standard Base64");
            assertThatThrownBy(() -> cryptoService.aesDecrypt(
                    new AesDecryptRequest(ciphertextBase64, malformed, ivBase64, null)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("keyBase64 is not valid standard Base64");
            assertThatThrownBy(() -> cryptoService.aesDecrypt(
                    new AesDecryptRequest(ciphertextBase64, keyBase64, malformed, null)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("ivBase64 is not valid standard Base64");
        }

        // Key sizes below, between and above the three AES key sizes.
        for (int bytes : new int[] {1, 15, 17, 20, 33}) {
            String badKey = standardBase64(new byte[bytes]);
            assertThatThrownBy(() -> cryptoService.aesDecrypt(
                    new AesDecryptRequest(ciphertextBase64, badKey, ivBase64, null)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("keyBase64 must decode to 16, 24 or 32 bytes");
        }

        // IV sizes around the mandatory 12 bytes.
        for (int bytes : new int[] {1, 11, 13, 16}) {
            String badIv = standardBase64(new byte[bytes]);
            assertThatThrownBy(() -> cryptoService.aesDecrypt(
                    new AesDecryptRequest(ciphertextBase64, keyBase64, badIv, null)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("ivBase64 must decode to exactly 12 bytes");
        }

        // Ciphertext payload sizes around the 16..8208-byte window (tag included).
        for (int bytes : new int[] {1, 15, 8209}) {
            String badCiphertext = standardBase64(new byte[bytes]);
            assertThatThrownBy(() -> cryptoService.aesDecrypt(
                    new AesDecryptRequest(badCiphertext, keyBase64, ivBase64, null)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("ciphertextBase64 must decode to between 16 and 8208 bytes");
        }

        // Blank / null fields are refused by the service guard as well as by bean validation.
        assertThatThrownBy(() -> cryptoService.aesDecrypt(new AesDecryptRequest("  ", keyBase64, ivBase64, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("ciphertextBase64 is required");
        assertThatThrownBy(() -> cryptoService.aesDecrypt(new AesDecryptRequest(ciphertextBase64, null, ivBase64, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("keyBase64 is required");
        assertThatThrownBy(() -> cryptoService.aesDecrypt(new AesDecryptRequest(ciphertextBase64, keyBase64, "", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("ivBase64 is required");
    }

    @Test
    @DisplayName("aes - should reject a caller-supplied IV, oversized plaintext/AAD and invalid decrypted UTF-8")
    void aesGcmShouldRejectSuppliedIvOversizedInputsAndInvalidUtf8() throws Exception {
        String keyBase64 = standardBase64(AES_KEY16);
        String ivBase64 = standardBase64(new byte[12]);

        // REQ-02: nonce reuse is refused at the service guard, not just by bean validation.
        assertThatThrownBy(() -> cryptoService.aesEncrypt(
                new AesEncryptRequest("payload", null, keyBase64, ivBase64)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("ivBase64 must not be supplied on encrypt: the server generates a fresh 12-byte IV for every call");
        assertThatThrownBy(() -> cryptoService.aesEncrypt(
                new AesEncryptRequest("payload", "aad", keyBase64, "")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("ivBase64 must not be supplied on encrypt: the server generates a fresh 12-byte IV for every call");

        // The documented ceilings are inclusive: 8192 plaintext bytes and 4096 AAD bytes round-trip.
        String atCapPlaintext = "a".repeat(8192);
        String atCapAad = "b".repeat(4096);
        AesEncryptResponse capped = cryptoService.aesEncrypt(
                new AesEncryptRequest(atCapPlaintext, atCapAad, keyBase64, null));
        assertThat(capped.aadBytes()).isEqualTo(4096);
        assertThat(Base64.getDecoder().decode(capped.ciphertextBase64())).hasSize(8192 + 16);
        assertThat(cryptoService.aesDecrypt(new AesDecryptRequest(
                capped.ciphertextBase64(), keyBase64, capped.ivBase64(), atCapAad)).plaintext())
                .isEqualTo(atCapPlaintext);

        // One byte over each ceiling is refused.
        assertThatThrownBy(() -> cryptoService.aesEncrypt(
                new AesEncryptRequest("a".repeat(8193), null, keyBase64, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("plaintext must be at most 8192 bytes");
        assertThatThrownBy(() -> cryptoService.aesEncrypt(
                new AesEncryptRequest("a", "b".repeat(4097), keyBase64, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("aad must be at most 4096 bytes");
        // 2731 three-byte code points is 8193 UTF-8 bytes inside a 2731-character string.
        assertThatThrownBy(() -> cryptoService.aesEncrypt(
                new AesEncryptRequest("\u2603".repeat(2731), null, keyBase64, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("plaintext must be at most 8192 bytes");
        // 1366 four-byte code points is 4097 AAD bytes but 1366 characters.
        assertThatThrownBy(() -> cryptoService.aesEncrypt(
                new AesEncryptRequest("a", "\ud834\udd1e".repeat(1366), keyBase64, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("aad must be at most 4096 bytes");

        // Invalid decrypted UTF-8: 0xC3 0x28 authenticates under the key but is not well-formed UTF-8.
        byte[] invalidUtf8 = {(byte) 0xC3, 0x28};
        byte[] iv = new byte[12];
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE,
                new SecretKeySpec(AES_KEY16.getBytes(StandardCharsets.UTF_8), "AES"),
                new GCMParameterSpec(128, iv));
        String sealedInvalidUtf8 = standardBase64(cipher.doFinal(invalidUtf8));

        assertThatThrownBy(() -> cryptoService.aesDecrypt(new AesDecryptRequest(
                sealedInvalidUtf8, keyBase64, standardBase64(iv), null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("decrypted plaintext is not valid UTF-8");
    }
}
