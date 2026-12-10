package io.github.gagankashyap2.clinic.user;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.github.gagankashyap2.clinic.TestDatabase;
import io.github.gagankashyap2.clinic.TestClinicalCrypto;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.text.ParseException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.ExecConfig;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** The API against a real Keycloak running the committed realm, with secrets generated for this run. */
// Debug web logging is on so that the log assertion also covers logged request and response bodies.
@SpringBootTest(properties = "logging.level.org.springframework.web=DEBUG")
// No request printing when a test fails: it would put tokens and one-time passwords in the build log.
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ExtendWith(OutputCaptureExtension.class)
class KeycloakIntegrationTest {

    private static final String ADMIN_PASSWORD = randomSecret();
    private static final String SERVICE_SECRET = randomSecret();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    // Removed by Testcontainers when the JVM exits, so the cached Spring context stays usable.
    private static final GenericContainer<?> KEYCLOAK = startKeycloak();

    @Autowired
    private MockMvcTester mvc;

    @Autowired
    private RequestMappingHandlerMapping requestMappingHandlerMapping;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        String issuer = keycloakUrl() + "/realms/clinic";
        registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> issuer);
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri",
                () -> issuer + "/protocol/openid-connect/certs");
        registry.add("clinic.keycloak.url", KeycloakIntegrationTest::keycloakUrl);
        registry.add("clinic.keycloak.client-secret", () -> SERVICE_SECRET);
        TestDatabase.register(registry);
        TestClinicalCrypto.register(registry);
    }

    @Test
    void realTokenCarriesSubjectAudienceAndRole() {
        TestUser patient = newUser("PATIENT");
        String token = patient.accessToken();

        assertThat(claims(token).getSubject()).isEqualTo(patient.id());
        assertThat(claims(token).getAudience()).contains("clinic-api");
        MvcTestResult me = mvc.get().uri("/api/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + token).exchange();
        assertThat(me).hasStatusOk().bodyJson().extractingPath("$.id").isEqualTo(patient.id());
        assertThat(me).bodyJson().extractingPath("$.roles").asArray().containsExactly("PATIENT");
        // The demo client passes on clinic roles only: no default, offline or Keycloak client roles.
        assertThat(realmRoles(token)).containsExactly("PATIENT");
        assertThat(claims(token).getClaim("resource_access")).isNull();
    }

    @Test
    void fifthFailedLoginLocksTheAccount() {
        TestUser spared = newUser("PATIENT");
        failLogins(spared, 4);
        assertThat(spared.passwordGrant().statusCode()).isEqualTo(200);

        TestUser locked = newUser("PATIENT");
        failLogins(locked, 4);
        assertThat(bruteForceStatus(locked).get("disabled").asBoolean()).isFalse();
        assertThat(bruteForceStatus(locked).get("numFailures").asInt()).isEqualTo(4);

        failLogins(locked, 1);

        assertThat(bruteForceStatus(locked).get("disabled").asBoolean()).isTrue();
        assertRefused(locked.passwordGrant());
    }

    private static void failLogins(TestUser user, int times) {
        for (int attempt = 0; attempt < times; attempt++) {
            assertRefused(passwordGrant(user.username(), "wrong-password-" + attempt));
        }
    }

    private static JsonNode bruteForceStatus(TestUser user) {
        return adminGet("/attack-detection/brute-force/users/" + user.id());
    }

    @Test
    void refreshTokensWorkOnceAndOfflineAccessIsRefused() {
        TestUser user = newUser("PATIENT");
        String refreshToken = json(user.passwordGrant()).get("refresh_token").asString();

        assertThat(refreshGrant(refreshToken).statusCode()).isEqualTo(200);
        assertRefused(refreshGrant(refreshToken));

        HttpResponse<String> offline = tokenRequest(Map.of("grant_type", "password", "client_id", "clinic-demo",
                "username", user.username(), "password", user.password(), "scope", "offline_access"));
        assertThat(offline.statusCode()).isEqualTo(400);
        assertThat(json(offline).get("error").asString()).isEqualTo("invalid_scope");
    }

    @Test
    void disabledUserGetsNoNewTokens() {
        TestUser admin = newUser("ADMIN");
        TestUser user = newUser("PATIENT");
        JsonNode tokens = json(user.passwordGrant());
        assertThat(tokens.get("expires_in").asInt()).isEqualTo(300);
        JWTClaimsSet claims = claims(tokens.get("access_token").asString());
        assertThat(Duration.between(claims.getIssueTime().toInstant(), claims.getExpirationTime().toInstant()))
                .isEqualTo(Duration.ofSeconds(300));

        // A second session, whose refresh token is not presented while the account is disabled.
        String untouched = json(user.passwordGrant()).get("refresh_token").asString();

        assertThat(put(admin, user.id() + "/enabled", "{\"enabled\":false}")).hasStatus(204);

        assertRefused(user.passwordGrant());
        assertRefused(refreshGrant(tokens.get("refresh_token").asString()));
        assertThat(adminGet("/users/" + user.id() + "/sessions")).isEmpty();
        // Sending only the changed field must not wipe the rest of the profile.
        JsonNode profile = adminGet("/users/" + user.id());
        assertThat(profile.get("email").asString()).isEqualTo(user.username() + "@example.test");
        assertThat(profile.get("firstName").asString()).isEqualTo("Test");
        assertThat(profile.get("lastName").asString()).isEqualTo("User");

        assertThat(put(admin, user.id() + "/enabled", "{\"enabled\":true}")).hasStatus(204);
        assertRefused(refreshGrant(untouched));
        assertThat(user.passwordGrant().statusCode()).isEqualTo(200);
    }

    @Test
    void roleChangeReplacesTheClinicRole() {
        TestUser admin = newUser("ADMIN");
        TestUser user = newUser("PATIENT");

        assertThat(put(admin, user.id() + "/role", "{\"role\":\"DOCTOR\"}")).hasStatus(204);

        assertThat(realmRoles(user.accessToken())).containsExactly("DOCTOR");
    }

    @Test
    void concurrentRoleChangesLeaveExactlyOneClinicRole() throws Exception {
        TestUser admin = newUser("ADMIN");
        TestUser user = newUser("PATIENT");
        List<Callable<Integer>> changes = new ArrayList<>();
        for (String role : List.of("DOCTOR", "ADMIN", "PATIENT", "DOCTOR", "ADMIN", "PATIENT", "DOCTOR", "ADMIN")) {
            changes.add(() -> put(admin, user.id() + "/role", "{\"role\":\"" + role + "\"}")
                    .getResponse().getStatus());
        }

        try (var executor = Executors.newFixedThreadPool(changes.size())) {
            for (var change : executor.invokeAll(changes)) {
                assertThat(change.get()).isEqualTo(204);
            }
        }

        assertThat(names(adminGet("/users/" + user.id() + "/role-mappings/realm")))
                .filteredOn(List.of("PATIENT", "DOCTOR", "ADMIN")::contains)
                .hasSize(1);
    }

    @Test
    void newAccountMustChangeItsOneTimePassword(CapturedOutput output) {
        TestUser admin = newUser("ADMIN");
        String username = "new-" + UUID.randomUUID();

        MvcTestResult created = createAccount(admin, username);

        assertThat(created).hasStatus(201);
        String oneTimePassword = JSON.readTree(body(created)).get("oneTimePassword").asString();
        assertThat(oneTimePassword).hasSizeGreaterThanOrEqualTo(20);

        // Disabling and enabling keeps the pending password change.
        String id = JSON.readTree(body(created)).get("id").asString();
        assertThat(put(admin, id + "/enabled", "{\"enabled\":false}")).hasStatus(204);
        assertThat(put(admin, id + "/enabled", "{\"enabled\":true}")).hasStatus(204);

        HttpResponse<String> blocked = passwordGrant(username, oneTimePassword);
        assertThat(blocked.statusCode()).isEqualTo(400);
        assertThat(json(blocked).get("error_description").asString()).isEqualTo("Account is not fully set up");

        String newPassword = randomSecret();
        String token = signInAndChangePassword(username, oneTimePassword, newPassword);
        assertThat(realmRoles(token)).containsExactly("DOCTOR");
        assertThat(claims(token).getAudience()).contains("clinic-api");
        assertThat(passwordGrant(username, newPassword).statusCode()).isEqualTo(200);
        assertRefused(passwordGrant(username, oneTimePassword));

        assertThat(createAccount(admin, username)).hasStatus(409);
        String basicHeader = Base64.getEncoder()
                .encodeToString(("clinic-admin-service:" + SERVICE_SECRET).getBytes(StandardCharsets.UTF_8));
        assertThat(output.getAll())
                .contains("CreatedUser[id=", "NewAccount[redacted]", "NewUser[redacted]")
                .doesNotContain(oneTimePassword, newPassword, SERVICE_SECRET, basicHeader, "Bearer ey",
                        username + "@example.test", "Marker-surname");
    }

    @Test
    void appAdminHasNoKeycloakAdminRights() {
        TestUser admin = newUser("ADMIN");
        TestUser victim = newUser("PATIENT");
        // Control: a user who does hold the Keycloak rights, signing in the same way.
        TestUser operator = newUser("PATIENT");
        grantRealmManagement(operator, "manage-users", "impersonation");

        // The token the app's client issues is not even addressed to the Admin API.
        assertThat(resetPassword(admin.accessToken(), victim)).isEqualTo(401);
        assertThat(impersonate(admin.accessToken(), victim)).isEqualTo(401);

        // Keycloak's own admin client issues tokens that are, and the app admin still has no rights.
        assertThat(resetPassword(adminCliToken(admin), victim)).isEqualTo(403);
        assertThat(impersonate(adminCliToken(admin), victim)).isEqualTo(403);
        assertThat(resetPassword(adminCliToken(operator), victim)).isEqualTo(204);
        assertThat(impersonate(adminCliToken(operator), victim)).isEqualTo(200);
    }

    private static String adminCliToken(TestUser user) {
        return json(tokenRequest(Map.of("grant_type", "password", "client_id", "admin-cli",
                "username", user.username(), "password", user.password())))
                .get("access_token").asString();
    }

    private static int resetPassword(String token, TestUser victim) {
        return send(request(keycloakUrl() + "/admin/realms/clinic/users/" + victim.id() + "/reset-password", token)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(
                        "{\"type\":\"password\",\"value\":\"" + randomSecret() + "\"}")))
                .statusCode();
    }

    private static int impersonate(String token, TestUser victim) {
        return send(request(keycloakUrl() + "/admin/realms/clinic/users/" + victim.id() + "/impersonation", token)
                .POST(HttpRequest.BodyPublishers.noBody()))
                .statusCode();
    }

    private static void grantRealmManagement(TestUser user, String... roles) {
        String client = adminGet("/clients?clientId=realm-management").get(0).get("id").asString();
        String representations = Arrays.stream(roles)
                .map(role -> adminGet("/clients/" + client + "/roles/" + role).toString())
                .collect(Collectors.joining(",", "[", "]"));
        assertThat(adminSend("POST", "/users/" + user.id() + "/role-mappings/clients/" + client, representations)
                .statusCode()).isEqualTo(204);
    }

    @Test
    void demoUserScriptRefusesUnsafePasswordsAndIsRepeatable() throws Exception {
        KEYCLOAK.copyFileToContainer(MountableFile.forHostPath("scripts/demo-users.sh", 0755),
                "/tmp/demo-users.sh");

        for (String unsafe : List.of("\"", "'", "\\")) {
            var refused = runDemoUsers(randomSecret() + unsafe);
            assertThat(refused.getExitCode()).isNotZero();
            assertThat(refused.getStderr()).contains("DEMO_ADMIN_PASSWORD must not contain");
        }
        assertThat(adminGet("/users?username=demo-patient&exact=true")).isEmpty();

        String password = randomSecret();
        assertThat(runDemoUsers(password).getExitCode()).isZero();
        assertThat(runDemoUsers(password).getExitCode()).isZero();
        assertThat(realmRoles(json(passwordGrant("demo-admin", password)).get("access_token").asString()))
                .containsExactly("ADMIN");
    }

    private static Container.ExecResult runDemoUsers(String adminPassword) throws Exception {
        return KEYCLOAK.execInContainer(ExecConfig.builder()
                .envVars(Map.of(
                        "DEMO_PATIENT_PASSWORD", randomSecret(),
                        "DEMO_DOCTOR_PASSWORD", randomSecret(),
                        "DEMO_ADMIN_PASSWORD", adminPassword))
                .command(new String[] {"bash", "/tmp/demo-users.sh"})
                .build());
    }

    private static void assertRefused(HttpResponse<String> tokenResponse) {
        assertThat(tokenResponse.statusCode()).isEqualTo(400);
        assertThat(json(tokenResponse).get("error").asString()).isEqualTo("invalid_grant");
    }

    @Test
    void applicationExposesOnlyTheListedRoutes() {
        List<String> routes = requestMappingHandlerMapping.getHandlerMethods().keySet().stream()
                .flatMap(info -> info.getPatternValues().stream()
                        .filter(path -> path.startsWith("/api"))
                        .map(path -> info.getMethodsCondition().getMethods() + " " + path))
                .toList();

        assertThat(routes).containsExactlyInAnyOrder(
                "[GET] /api/me",
                "[GET] /api/reminders",
                "[GET] /api/admin/audit/export",
                "[POST] /api/admin/users",
                "[POST] /api/admin/clinical-records/rotate",
                "[PUT] /api/admin/users/{id}/enabled",
                "[PUT] /api/admin/users/{id}/role",
                "[POST] /api/slots",
                "[GET] /api/slots",
                "[DELETE] /api/slots/{id}",
                "[GET] /api/doctor/slots",
                "[GET] /api/doctor/bookings",
                "[POST] /api/bookings",
                "[GET] /api/bookings",
                "[GET] /api/bookings/{id}",
                "[POST] /api/bookings/{id}/cancel",
                "[POST] /api/bookings/{id}/accept",
                "[POST] /api/bookings/{id}/refuse",
                "[POST] /api/notes",
                "[GET] /api/notes",
                "[GET] /api/notes/{id}",
                "[POST] /api/prescriptions",
                "[GET] /api/prescriptions",
                "[GET] /api/prescriptions/{id}",
                "[GET] /api/doctor/patients/{patientId}/notes",
                "[GET] /api/doctor/patients/{patientId}/notes/{id}",
                "[GET] /api/doctor/patients/{patientId}/prescriptions",
                "[GET] /api/doctor/patients/{patientId}/prescriptions/{id}",
                "[PUT] /api/consents/{doctorId}",
                "[DELETE] /api/consents/{doctorId}",
                "[GET] /api/consents",
                "[POST] /api/admin/patients/{patientId}/break-glass",
                "[POST] /api/attachments",
                "[GET] /api/attachments",
                "[GET] /api/attachments/{id}",
                "[GET] /api/doctor/patients/{patientId}/attachments",
                "[GET] /api/doctor/patients/{patientId}/attachments/{id}",
                "[POST] /api/admin/patients/{patientId}/break-glass/attachments/{id}",
                "[GET] /api/break-glass",
                "[GET] /api/admin/audit/verify");
    }

    @Test
    void serviceAccountHoldsOnlyManageUsers() {
        String serviceAccount = serviceAccountId();
        JsonNode mappings = adminGet("/users/" + serviceAccount + "/role-mappings");

        assertThat(mappings.has("realmMappings")).isFalse();
        assertThat(mappings.get("clientMappings").propertyNames()).containsExactly("realm-management");
        assertThat(names(mappings.get("clientMappings").get("realm-management").get("mappings")))
                .containsExactly("manage-users");
        // Composite roles included.
        String realmManagement = adminGet("/clients?clientId=realm-management").get(0).get("id").asString();
        assertThat(names(adminGet("/users/" + serviceAccount + "/role-mappings/clients/" + realmManagement
                + "/composite"))).containsExactly("manage-users");
        assertThat(names(adminGet("/users/" + serviceAccount + "/role-mappings/realm/composite"))).isEmpty();
        assertThat(adminGet("/users/" + serviceAccount + "/groups")).isEmpty();
    }

    @Test
    void adminCannotModifyThemselvesOrServiceAccounts() {
        TestUser admin = newUser("ADMIN");

        for (String id : List.of(admin.id(), admin.id().toUpperCase(), serviceAccountId())) {
            assertThat(put(admin, id + "/enabled", "{\"enabled\":false}")).hasStatus(403);
            assertThat(put(admin, id + "/role", "{\"role\":\"PATIENT\"}")).hasStatus(403);
        }

        assertThat(adminGet("/users/" + admin.id()).get("enabled").asBoolean()).isTrue();
        assertThat(realmRoles(admin.accessToken())).containsExactly("ADMIN");
        assertThat(put(admin, UUID.randomUUID() + "/enabled", "{\"enabled\":false}")).hasStatus(404);
    }

    private MvcTestResult createAccount(TestUser admin, String username) {
        return mvc.post().uri("/api/admin/users")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + admin.accessToken())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"username":"%s","email":"%s@example.test","firstName":"Test","lastName":"Marker-surname",\
                        "role":"DOCTOR"}""".formatted(username, username))
                .exchange();
    }

    private MvcTestResult put(TestUser admin, String path, String body) {
        return mvc.put().uri("/api/admin/users/" + path)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + admin.accessToken())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
                .exchange();
    }

    private static byte[] body(MvcTestResult result) {
        return result.getResponse().getContentAsByteArray();
    }

    private record TestUser(String id, String username, String password) {

        HttpResponse<String> passwordGrant() {
            return KeycloakIntegrationTest.passwordGrant(username, password);
        }

        String accessToken() {
            return json(passwordGrant()).get("access_token").asString();
        }
    }

    /** Creates a ready-to-use account directly in Keycloak. */
    private static TestUser newUser(String role) {
        String username = "user-" + UUID.randomUUID();
        String password = randomSecret();
        HttpResponse<String> created = adminSend("POST", "/users", JSON.writeValueAsString(Map.of(
                "username", username,
                "email", username + "@example.test",
                "firstName", "Test",
                "lastName", "User",
                "enabled", true,
                "credentials", List.of(Map.of("type", "password", "value", password, "temporary", false)))));
        assertThat(created.statusCode()).isEqualTo(201);
        String location = created.headers().firstValue("Location").orElseThrow();
        String id = location.substring(location.lastIndexOf('/') + 1);
        String roleJson = adminGet("/roles/" + role).toString();
        assertThat(adminSend("POST", "/users/" + id + "/role-mappings/realm", "[" + roleJson + "]").statusCode())
                .isEqualTo(204);
        return new TestUser(id, username, password);
    }

    /** Authorization code flow with PKCE, completing the forced password change on the way. */
    private static String signInAndChangePassword(String username, String password, String newPassword) {
        String verifier = randomSecret().replace("=", "") + randomSecret().replace("=", "");
        String redirect = "http://localhost:8080/callback";
        Map<String, String> cookies = new LinkedHashMap<>();
        String authorize = keycloakUrl() + "/realms/clinic/protocol/openid-connect/auth?" + form(Map.of(
                "client_id", "clinic-demo",
                "redirect_uri", redirect,
                "response_type", "code",
                "scope", "openid",
                "code_challenge", challenge(verifier),
                "code_challenge_method", "S256"));

        HttpResponse<String> loginPage = browse(cookies, HttpRequest.newBuilder(URI.create(authorize)));
        HttpResponse<String> changePage = browse(cookies, formPost(formAction(loginPage),
                Map.of("username", username, "password", password)));
        if (changePage.statusCode() == 302) {
            changePage = browse(cookies, HttpRequest.newBuilder(
                    URI.create(changePage.headers().firstValue("Location").orElseThrow())));
        }
        assertThat(changePage.body()).contains("password-new");
        // The one-time password cannot be kept as the new password.
        HttpResponse<String> reused = browse(cookies, formPost(formAction(changePage),
                Map.of("password-new", password, "password-confirm", password)));
        assertThat(reused.headers().firstValue("Location")).isEmpty();
        assertThat(reused.body()).contains("must not be equal", "password-new");
        HttpResponse<String> done = browse(cookies, formPost(formAction(reused),
                Map.of("password-new", newPassword, "password-confirm", newPassword)));

        String location = done.headers().firstValue("Location").orElseThrow();
        assertThat(location).startsWith(redirect);
        Matcher code = Pattern.compile("[?&]code=([^&]+)").matcher(location);
        assertThat(code.find()).isTrue();
        return json(tokenRequest(Map.of(
                "grant_type", "authorization_code",
                "client_id", "clinic-demo",
                "redirect_uri", redirect,
                "code", code.group(1),
                "code_verifier", verifier))).get("access_token").asString();
    }

    private static String formAction(HttpResponse<String> page) {
        Matcher action = Pattern.compile("action=\"([^\"]+)\"").matcher(page.body());
        assertThat(action.find()).isTrue();
        return action.group(1).replace("&amp;", "&");
    }

    private static HttpResponse<String> browse(Map<String, String> cookies, HttpRequest.Builder request) {
        if (!cookies.isEmpty()) {
            request.header("Cookie", cookies.entrySet().stream()
                    .map(cookie -> cookie.getKey() + "=" + cookie.getValue())
                    .collect(Collectors.joining("; ")));
        }
        HttpResponse<String> response = send(request);
        for (String header : response.headers().allValues("Set-Cookie")) {
            String[] pair = header.split(";", 2)[0].split("=", 2);
            cookies.put(pair[0], pair[1]);
        }
        return response;
    }

    private static HttpResponse<String> passwordGrant(String username, String password) {
        return tokenRequest(Map.of("grant_type", "password", "client_id", "clinic-demo",
                "username", username, "password", password));
    }

    private static HttpResponse<String> refreshGrant(String refreshToken) {
        return tokenRequest(Map.of("grant_type", "refresh_token", "client_id", "clinic-demo",
                "refresh_token", refreshToken));
    }

    private static HttpResponse<String> tokenRequest(Map<String, String> parameters) {
        return send(formPost(keycloakUrl() + "/realms/clinic/protocol/openid-connect/token", parameters));
    }

    private static HttpRequest.Builder formPost(String url, Map<String, String> parameters) {
        return HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form(parameters)));
    }

    private static String form(Map<String, String> parameters) {
        return parameters.entrySet().stream()
                .map(entry -> entry.getKey() + "=" + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }

    private static String masterToken(String url) {
        return json(send(formPost(url + "/realms/master/protocol/openid-connect/token",
                Map.of("grant_type", "password", "client_id", "admin-cli",
                        "username", "admin", "password", ADMIN_PASSWORD))))
                .get("access_token").asString();
    }

    private static HttpResponse<String> adminSend(String method, String path, String body) {
        return send(request(keycloakUrl() + "/admin/realms/clinic" + path, masterToken(keycloakUrl()))
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body)));
    }

    private static JsonNode adminGet(String path) {
        HttpResponse<String> response =
                send(request(keycloakUrl() + "/admin/realms/clinic" + path, masterToken(keycloakUrl())));
        assertThat(response.statusCode()).isEqualTo(200);
        return json(response);
    }

    private static String serviceAccountId() {
        return adminGet("/users?username=service-account-clinic-admin-service&exact=true").get(0).get("id").asString();
    }

    private static HttpRequest.Builder request(String url, String token) {
        return HttpRequest.newBuilder(URI.create(url)).header("Authorization", "Bearer " + token);
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) {
        try {
            return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static JsonNode json(HttpResponse<String> response) {
        return JSON.readTree(response.body());
    }

    private static List<String> names(JsonNode roles) {
        List<String> names = new ArrayList<>();
        roles.forEach(role -> names.add(role.get("name").asString()));
        return names;
    }

    private static JWTClaimsSet claims(String token) {
        try {
            return SignedJWT.parse(token).getJWTClaimsSet();
        } catch (ParseException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> realmRoles(String token) {
        Map<?, ?> access = (Map<?, ?>) claims(token).getClaim("realm_access");
        return ((List<?>) access.get("roles")).stream()
                .map(String::valueOf)
                .toList();
    }

    private static String challenge(String verifier) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String randomSecret() {
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().encodeToString(bytes);
    }

    private static String keycloakUrl() {
        return url(KEYCLOAK);
    }

    private static String url(GenericContainer<?> keycloak) {
        return "http://" + keycloak.getHost() + ":" + keycloak.getMappedPort(8080);
    }

    /** The image the compose file runs, so tests and the local stack cannot drift apart. */
    private static String keycloakImage() {
        try {
            Map<String, Map<String, Map<String, Object>>> compose =
                    new Yaml().load(Files.readString(Path.of("docker-compose.yml")));
            return (String) compose.get("services").get("keycloak").get("image");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static GenericContainer<?> startKeycloak() {
        GenericContainer<?> keycloak = new GenericContainer<>(keycloakImage())
                .withEnv("KC_BOOTSTRAP_ADMIN_USERNAME", "admin")
                .withEnv("KC_BOOTSTRAP_ADMIN_PASSWORD", ADMIN_PASSWORD)
                .withEnv("CLINIC_SERVICE_CLIENT_SECRET", SERVICE_SECRET)
                .withCopyFileToContainer(MountableFile.forHostPath("keycloak/clinic-realm.json", 0644),
                        "/opt/keycloak/data/import/clinic-realm.json")
                .withCommand("start-dev", "--import-realm")
                .withExposedPorts(8080)
                .waitingFor(Wait.forHttp("/realms/clinic").forPort(8080).withStartupTimeout(Duration.ofMinutes(3)));
        keycloak.start();
        prepareRealm(url(keycloak));
        return keycloak;
    }

    /**
     * Test-only changes. The committed realm keeps the password grant off, and Keycloak's quick login
     * check would lock an account after two fast failures, hiding the failure count under test.
     */
    private static void prepareRealm(String url) {
        String token = masterToken(url);
        String realm = url + "/admin/realms/clinic";
        update(realm, token, "{\"quickLoginCheckMilliSeconds\":0}");
        for (String clientId : List.of("clinic-demo", "admin-cli")) {
            ObjectNode client = (ObjectNode) json(send(request(realm + "/clients?clientId=" + clientId, token))).get(0);
            assertThat(client.get("directAccessGrantsEnabled").asBoolean()).isFalse();
            client.put("directAccessGrantsEnabled", true);
            update(realm + "/clients/" + client.get("id").asString(), token, client.toString());
        }
    }

    private static void update(String url, String token, String body) {
        assertThat(send(request(url, token)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body))).statusCode())
                .isEqualTo(204);
    }
}
