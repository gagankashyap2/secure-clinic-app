package io.github.gagankashyap2.clinic.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

/** Token validation, role rules and bad input, with locally signed tokens and a local key set. */
// Pinned: log levels set by another test class otherwise carry over within the same JVM.
@SpringBootTest(properties = "logging.level.org.springframework.web=INFO")
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class SecurityRulesTest {

    private static final String ISSUER = "http://issuer.example.test/realms/clinic";
    private static final RSAKey KEY = newKey();
    private static final HttpServer JWKS = serveKeys();

    @Autowired
    private MockMvcTester mvc;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> ISSUER);
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri",
                () -> "http://127.0.0.1:" + JWKS.getAddress().getPort() + "/certs");
        // Nothing listens here: an allowed admin request fails downstream instead of reaching a Keycloak.
        registry.add("clinic.keycloak.url", () -> "http://127.0.0.1:1");
    }

    @AfterAll
    static void stopServer() {
        JWKS.stop(0);
    }

    /** Control for the rejections below: the same token with nothing wrong is accepted. */
    @Test
    void validTokenIsAccepted() {
        assertThat(getMe(sign(KEY, claims("PATIENT").build())))
                .hasStatusOk()
                .bodyJson()
                .extractingPath("$.roles").asArray().containsExactly("PATIENT");
    }

    @Test
    void missingTokenIsRejected() {
        assertThat(mvc.get().uri("/api/me")).hasStatus(401);
    }

    @Test
    void csrfProtectionIsSkippedOnlyForTheBearerApi() {
        // Without a token the API answers 401, not a CSRF 403.
        assertThat(mvc.post().uri("/api/admin/users")).hasStatus(401);
        assertThat(mvc.post().uri("/not-the-api")).hasStatus(403);
    }

    @Test
    void garbageTokenIsRejected() {
        assertThat(getMe("not-a-token")).hasStatus(401);
    }

    @Test
    void wrongSignatureIsRejected() {
        // Same key id as the published key, different private key.
        assertThat(getMe(sign(newKey(), claims("ADMIN").build()))).hasStatus(401);
    }

    @Test
    void wrongIssuerIsRejected() {
        var claims = claims("ADMIN").issuer("http://other.example.test/realms/clinic").build();
        assertThat(getMe(sign(KEY, claims))).hasStatus(401);
    }

    @Test
    void wrongAudienceIsRejected() {
        var claims = claims("ADMIN").audience("another-api").build();
        assertThat(getMe(sign(KEY, claims))).hasStatus(401);
    }

    @Test
    void expiredTokenIsRejected() {
        var claims = claims("ADMIN").expirationTime(Date.from(Instant.now().minusSeconds(120))).build();
        assertThat(getMe(sign(KEY, claims))).hasStatus(401);
    }

    @Test
    void tokenWithoutExpiryIsRejected() {
        var claims = claims("ADMIN").expirationTime(null).build();
        assertThat(getMe(sign(KEY, claims))).hasStatus(401);
    }

    @Test
    void tokenWithoutSubjectIsRejected() {
        var claims = claims("ADMIN").subject(null).build();
        assertThat(getMe(sign(KEY, claims))).hasStatus(401);
    }

    @Test
    void badInputGetsAGenericAnswerAndIsNotLogged(CapturedOutput output) {
        String bearer = "Bearer " + sign(KEY, claims("ADMIN").build());
        String invalid = """
                {"username":"new.user","email":"marker-email","firstName":"marker-name","lastName":"",\
                "role":"PATIENT"}""";
        String unknownRole = "{\"role\":\"marker-role\"}";
        String broken = "{\"role\": marker-broken";
        String role = "/api/admin/users/" + UUID.randomUUID() + "/role";

        for (var request : List.of(
                mvc.post().uri("/api/admin/users").content(invalid),
                mvc.put().uri(role).content(unknownRole),
                mvc.put().uri(role).content(broken),
                mvc.put().uri("/api/admin/users/not-a-uuid/role").content("{\"role\":\"PATIENT\"}"))) {
            assertThat(request.header(HttpHeaders.AUTHORIZATION, bearer).contentType(MediaType.APPLICATION_JSON))
                    .hasStatus(400)
                    .bodyJson()
                    .extractingPath("$.detail").isEqualTo("Invalid request");
        }

        // At the default log level. "Failed to convert" starts the type mismatch message.
        assertThat(output.getAll())
                .doesNotContain("marker-email", "marker-name", "marker-role", "marker-broken", "Failed to convert");
    }

    static Stream<Arguments> roleMatrix() {
        String id = "/api/admin/users/" + UUID.randomUUID();
        String account = """
                {"username":"new.user","email":"new.user@example.test","firstName":"New","lastName":"User",\
                "role":"PATIENT"}""";
        // An admin passes authorization and then gets 502, because no Keycloak is running.
        return Stream.of(
                        new Object[] {HttpMethod.GET, "/api/me", "", 200, 200, 200},
                        new Object[] {HttpMethod.POST, "/api/admin/users", account, 403, 403, 502},
                        new Object[] {HttpMethod.PUT, id + "/enabled", "{\"enabled\":false}", 403, 403, 502},
                        new Object[] {HttpMethod.PUT, id + "/role", "{\"role\":\"ADMIN\"}", 403, 403, 502})
                .flatMap(row -> Stream.of(
                        Arguments.of(row[0], row[1], row[2], null, 401),
                        Arguments.of(row[0], row[1], row[2], "UNMAPPED", 403),
                        Arguments.of(row[0], row[1], row[2], "PATIENT", row[3]),
                        Arguments.of(row[0], row[1], row[2], "DOCTOR", row[4]),
                        Arguments.of(row[0], row[1], row[2], "ADMIN", row[5])));
    }

    @ParameterizedTest(name = "{0} {1} as {3} gives {4}")
    @MethodSource("roleMatrix")
    void roleMatrixIsEnforced(HttpMethod method, String path, String body, String role, int status) {
        var request = mvc.method(method).uri(path).contentType(MediaType.APPLICATION_JSON).content(body);
        if (role != null) {
            request.header(HttpHeaders.AUTHORIZATION, "Bearer " + sign(KEY, claims(role).build()));
        }
        assertThat(request).hasStatus(status);
    }

    @Test
    void unlistedRoutesAreDeniedEvenToAdmins() {
        String bearer = "Bearer " + sign(KEY, claims("ADMIN").build());
        assertThat(mvc.get().uri("/api/admin/users").header(HttpHeaders.AUTHORIZATION, bearer)).hasStatus(403);
        assertThat(mvc.get().uri("/actuator/env").header(HttpHeaders.AUTHORIZATION, bearer)).hasStatus(403);
    }

    @Test
    void reservedUsernameIsRejected() {
        String bearer = "Bearer " + sign(KEY, claims("ADMIN").build());
        assertThat(mvc.post().uri("/api/admin/users").header(HttpHeaders.AUTHORIZATION, bearer)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"username":"service-account-x","email":"x@example.test","firstName":"A","lastName":"B",\
                        "role":"PATIENT"}"""))
                .hasStatus(400);
    }

    private MvcTestResult getMe(String token) {
        return mvc.get().uri("/api/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + token).exchange();
    }

    private static JWTClaimsSet.Builder claims(String role) {
        Instant now = Instant.now();
        return new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .audience("clinic-api")
                .subject(UUID.randomUUID().toString())
                .issueTime(Date.from(now.minusSeconds(600)))
                .expirationTime(Date.from(now.plusSeconds(300)))
                .claim("realm_access", Map.of("roles", List.of(role)));
    }

    private static String sign(RSAKey key, JWTClaimsSet claims) {
        try {
            var token = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
            token.sign(new RSASSASigner(key));
            return token.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static RSAKey newKey() {
        try {
            return new RSAKeyGenerator(2048).keyID("test-key").generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static HttpServer serveKeys() {
        try {
            byte[] body = new JWKSet(KEY.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/certs", exchange -> {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
