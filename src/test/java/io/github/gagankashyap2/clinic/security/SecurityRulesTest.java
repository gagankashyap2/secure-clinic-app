package io.github.gagankashyap2.clinic.security;

import static io.github.gagankashyap2.clinic.TestTokens.sign;
import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jwt.JWTClaimsSet;
import io.github.gagankashyap2.clinic.TestDatabase;
import io.github.gagankashyap2.clinic.TestClinicalCrypto;
import io.github.gagankashyap2.clinic.TestTokens;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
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

    @Autowired
    private MockMvcTester mvc;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TestTokens.register(registry);
        TestDatabase.register(registry);
        TestClinicalCrypto.register(registry);
        // Nothing listens here: an allowed admin request fails downstream instead of reaching a Keycloak.
        registry.add("clinic.keycloak.url", () -> "http://127.0.0.1:1");
    }

    /** Control for the rejections below: the same token with nothing wrong is accepted. */
    @Test
    void validTokenIsAccepted() {
        assertThat(getMe(sign(claims("PATIENT").build())))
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
        assertThat(getMe(sign(TestTokens.newKey(), claims("ADMIN").build()))).hasStatus(401);
    }

    @Test
    void wrongIssuerIsRejected() {
        var claims = claims("ADMIN").issuer("http://other.example.test/realms/clinic").build();
        assertThat(getMe(sign(claims))).hasStatus(401);
    }

    @Test
    void wrongAudienceIsRejected() {
        var claims = claims("ADMIN").audience("another-api").build();
        assertThat(getMe(sign(claims))).hasStatus(401);
    }

    @Test
    void expiredTokenIsRejected() {
        var claims = claims("ADMIN").expirationTime(Date.from(Instant.now().minusSeconds(120))).build();
        assertThat(getMe(sign(claims))).hasStatus(401);
    }

    @Test
    void tokenWithoutExpiryIsRejected() {
        var claims = claims("ADMIN").expirationTime(null).build();
        assertThat(getMe(sign(claims))).hasStatus(401);
    }

    @Test
    void tokenWithoutSubjectIsRejected() {
        var claims = claims("ADMIN").subject(null).build();
        assertThat(getMe(sign(claims))).hasStatus(401);
    }

    @Test
    void badInputGetsAGenericAnswerAndIsNotLogged(CapturedOutput output) {
        String bearer = "Bearer " + sign(claims("ADMIN").build());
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
        String slot = "/api/slots/" + UUID.randomUUID();
        String booking = "/api/bookings/" + UUID.randomUUID();
        Instant start = Instant.now().plus(Duration.ofDays(1));
        String period = "{\"start\":\"%s\",\"end\":\"%s\"}".formatted(start, start.plus(Duration.ofMinutes(30)));
        String newBooking = "{\"slotId\":\"" + UUID.randomUUID() + "\"}";
        String note = "{\"patientId\":\"" + UUID.randomUUID() + "\",\"appointmentId\":\""
                + UUID.randomUUID() + "\",\"content\":\"synthetic note\"}";
        String prescription = "{\"patientId\":\"" + UUID.randomUUID() + "\",\"appointmentId\":\""
                + UUID.randomUUID() + "\",\"medication\":\"synthetic medication\",\"dose\":\"1 unit\","
                + "\"instructions\":\"synthetic instructions\"}";
        String ofPatient = "/api/doctor/patients/" + UUID.randomUUID();
        String consent = "/api/consents/" + UUID.randomUUID();
        String breakGlass = "/api/admin/patients/" + UUID.randomUUID() + "/break-glass";
        String reason = "{\"reason\":\"synthetic emergency reason\"}";
        // An admin passes authorization and then gets 502, because no Keycloak is running. A permitted
        // appointment request for a random id gets 404.
        return Stream.of(
                        new Object[] {HttpMethod.GET, "/api/me", "", 200, 200, 200},
                        new Object[] {HttpMethod.POST, "/api/admin/users", account, 403, 403, 502},
                        new Object[] {HttpMethod.POST, "/api/admin/clinical-records/rotate", "", 403, 403, 200},
                        new Object[] {HttpMethod.PUT, id + "/enabled", "{\"enabled\":false}", 403, 403, 502},
                        new Object[] {HttpMethod.PUT, id + "/role", "{\"role\":\"ADMIN\"}", 403, 403, 502},
                        new Object[] {HttpMethod.POST, "/api/slots", period, 403, 201, 403},
                        new Object[] {HttpMethod.GET, "/api/slots", "", 200, 403, 403},
                        new Object[] {HttpMethod.DELETE, slot, "", 403, 404, 403},
                        new Object[] {HttpMethod.GET, "/api/doctor/slots", "", 403, 200, 403},
                        new Object[] {HttpMethod.GET, "/api/doctor/bookings", "", 403, 200, 403},
                        new Object[] {HttpMethod.POST, "/api/bookings", newBooking, 404, 403, 403},
                        new Object[] {HttpMethod.GET, "/api/bookings", "", 200, 403, 403},
                        new Object[] {HttpMethod.GET, booking, "", 404, 403, 403},
                        new Object[] {HttpMethod.POST, "/api/notes", note, 403, 404, 403},
                        new Object[] {HttpMethod.GET, "/api/notes", "", 200, 403, 403},
                        new Object[] {HttpMethod.GET, "/api/notes/" + UUID.randomUUID(), "", 404, 403, 403},
                        new Object[] {HttpMethod.POST, "/api/prescriptions", prescription, 403, 404, 403},
                        new Object[] {HttpMethod.GET, "/api/prescriptions", "", 200, 403, 403},
                        new Object[] {HttpMethod.GET, "/api/prescriptions/" + UUID.randomUUID(), "", 404, 403, 403},
                        new Object[] {HttpMethod.POST, booking + "/cancel", "", 404, 403, 403},
                        new Object[] {HttpMethod.POST, booking + "/accept", "", 403, 404, 403},
                        new Object[] {HttpMethod.POST, booking + "/refuse", "", 403, 404, 403},
                        // A doctor without consent is refused before anything is looked up.
                        new Object[] {HttpMethod.GET, ofPatient + "/notes", "", 403, 403, 403},
                        new Object[] {HttpMethod.GET, ofPatient + "/notes/" + UUID.randomUUID(), "", 403, 403, 403},
                        new Object[] {HttpMethod.GET, ofPatient + "/prescriptions", "", 403, 403, 403},
                        new Object[] {HttpMethod.GET, ofPatient + "/prescriptions/" + UUID.randomUUID(), "",
                            403, 403, 403},
                        new Object[] {HttpMethod.PUT, consent, "", 204, 403, 403},
                        new Object[] {HttpMethod.DELETE, consent, "", 204, 403, 403},
                        new Object[] {HttpMethod.GET, "/api/consents", "", 200, 403, 403},
                        new Object[] {HttpMethod.GET, "/api/break-glass", "", 200, 403, 403},
                        new Object[] {HttpMethod.POST, breakGlass, reason, 403, 403, 200},
                        // The upload takes raw bytes, so a doctor's JSON is a wrong content type.
                        new Object[] {HttpMethod.POST, "/api/attachments", "", 403, 415, 403},
                        new Object[] {HttpMethod.GET, "/api/attachments", "", 200, 403, 403},
                        new Object[] {HttpMethod.GET, "/api/attachments/" + UUID.randomUUID(), "", 404, 403, 403},
                        new Object[] {HttpMethod.GET, ofPatient + "/attachments", "", 403, 403, 403},
                        new Object[] {HttpMethod.GET, ofPatient + "/attachments/" + UUID.randomUUID(), "",
                            403, 403, 403},
                        new Object[] {HttpMethod.POST, breakGlass + "/attachments/" + UUID.randomUUID(), reason,
                            403, 403, 404},
                        new Object[] {HttpMethod.GET, "/api/admin/audit/verify", "", 403, 403, 200})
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
        var request = mvc.method(method).uri(path).contentType(MediaType.APPLICATION_JSON).content(body)
                .header("Idempotency-Key", UUID.randomUUID());
        if (role != null) {
            request.header(HttpHeaders.AUTHORIZATION, "Bearer " + sign(claims(role).build()));
        }
        assertThat(request).hasStatus(status);
    }

    @Test
    void unlistedRoutesAreDeniedEvenToAdmins() {
        String bearer = "Bearer " + sign(claims("ADMIN").build());
        assertThat(mvc.get().uri("/api/admin/users").header(HttpHeaders.AUTHORIZATION, bearer)).hasStatus(403);
        assertThat(mvc.get().uri("/actuator/env").header(HttpHeaders.AUTHORIZATION, bearer)).hasStatus(403);
        for (String role : List.of("PATIENT", "DOCTOR", "ADMIN")) {
            String other = "Bearer " + sign(claims(role).build());
            for (var request : List.of(
                    mvc.get().uri("/api/slots/" + UUID.randomUUID()),
                    mvc.put().uri("/api/slots/" + UUID.randomUUID()),
                    mvc.delete().uri("/api/bookings/" + UUID.randomUUID()),
                    mvc.get().uri("/api/doctor"))) {
                assertThat(request.header(HttpHeaders.AUTHORIZATION, other)).hasStatus(403);
            }
        }
    }

    @Test
    void reservedUsernameIsRejected() {
        String bearer = "Bearer " + sign(claims("ADMIN").build());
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
        return TestTokens.claims(UUID.randomUUID(), role);
    }
}
