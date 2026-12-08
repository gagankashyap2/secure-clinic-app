package io.github.gagankashyap2.clinic.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.gagankashyap2.clinic.TestClinicalCrypto;
import io.github.gagankashyap2.clinic.TestDatabase;
import io.github.gagankashyap2.clinic.TestTokens;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.web.client.RestClientException;

/** US-10: role and other user changes are recorded, as intent before Keycloak and outcome after. */
// Pinned: log levels set by another test class otherwise carry over within the same JVM.
@SpringBootTest(properties = "logging.level.org.springframework.web=INFO")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class UserAuditTest {

    private record Entry(String action, String outcome, UUID target, String code) {
    }

    @Autowired
    private MockMvcTester mvc;

    @MockitoBean
    private KeycloakUserClient keycloak;

    @Value("${spring.datasource.url}")
    private String url;

    private final UUID admin = UUID.randomUUID();
    private final UUID user = UUID.randomUUID();
    /** What was committed and anchored at the moment each change reached Keycloak. */
    private final List<List<Entry>> seenByKeycloak = new ArrayList<>();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TestTokens.register(registry);
        TestDatabase.registerNew(registry);
        TestClinicalCrypto.register(registry);
    }

    @BeforeEach
    void keycloakKnowsTheUser() throws IOException {
        owner().sql("truncate audit_log").update();
        Files.deleteIfExists(headFile());
        when(keycloak.find(user)).thenReturn(Optional.of(new KeycloakUserClient.ExistingUser("someone")));
        when(keycloak.create(any())).thenAnswer(call -> {
            look();
            return user;
        });
        doAnswer(call -> look()).when(keycloak).setEnabled(any(), anyBoolean());
        doAnswer(call -> look()).when(keycloak).setRole(any(), any());
    }

    @Test
    void everyUserChangeIsAnchoredAsIntentBeforeAndOutcomeAfter() {
        assertThat(setRole(user, "DOCTOR")).hasStatus(204);
        assertThat(setEnabled(user, false)).hasStatus(204);
        assertThat(setEnabled(user, true)).hasStatus(204);
        assertThat(create()).hasStatus(201);

        List<Entry> all = entries();
        assertThat(all).containsExactly(
                new Entry("USER_ROLE", "INTENT", user, "DOCTOR"),
                new Entry("USER_ROLE", "SUCCEEDED", user, "DOCTOR"),
                new Entry("USER_DISABLE", "INTENT", user, null),
                new Entry("USER_DISABLE", "SUCCEEDED", user, null),
                new Entry("USER_ENABLE", "INTENT", user, null),
                new Entry("USER_ENABLE", "SUCCEEDED", user, null),
                new Entry("USER_CREATE", "INTENT", null, "PATIENT"),
                new Entry("USER_CREATE", "SUCCEEDED", user, "PATIENT"));
        // At each call the intent was already in the database; creation also assigns the role.
        assertThat(seenByKeycloak).containsExactly(all.subList(0, 1), all.subList(0, 3), all.subList(0, 5),
                all.subList(0, 7), all.subList(0, 7));
        assertThat(owner().sql("select distinct actor_id from audit_log").query(UUID.class).list())
                .containsExactly(admin);
    }

    @Test
    void aFailedChangeAndARefusedOneAreRecorded() {
        doAnswer(call -> {
            throw new RestClientException("synthetic");
        }).when(keycloak).setRole(any(), any());

        assertThat(setRole(user, "ADMIN")).hasStatus(502);
        assertThat(setRole(admin, "PATIENT")).hasStatus(403);

        assertThat(entries()).containsExactly(
                new Entry("USER_ROLE", "INTENT", user, "ADMIN"),
                new Entry("USER_ROLE", "FAILED", user, "ADMIN"),
                new Entry("USER_ROLE", "DENIED", admin, "SELF"));
    }

    @Test
    void withoutAnIntentEntryKeycloakIsNotChanged() throws IOException {
        assertThat(setRole(user, "DOCTOR")).hasStatus(204);
        Files.delete(headFile());
        seenByKeycloak.clear();

        assertThat(setRole(user, "ADMIN")).hasStatus(503);
        assertThat(setEnabled(user, false)).hasStatus(503);
        assertThat(create()).hasStatus(503);

        assertThat(seenByKeycloak).isEmpty();
        verify(keycloak, never()).create(any());
    }

    /** The change has happened by then, and a new account's one-time password must still be returned. */
    @Test
    void aLostOutcomeDoesNotChangeTheAnswer() {
        owner().sql("alter table audit_log add constraint no_outcome check (outcome <> 'SUCCEEDED')").update();
        try {
            assertThat(create()).hasStatus(201).bodyJson().extractingPath("$.oneTimePassword").isNotNull();

            assertThat(entries()).containsExactly(new Entry("USER_CREATE", "INTENT", null, "PATIENT"));
        } finally {
            owner().sql("alter table audit_log drop constraint no_outcome").update();
        }
    }

    private Object look() throws IOException {
        List<Entry> committed = entries();
        assertThat(Files.readString(headFile())).startsWith("v1 " + committed.size() + " ");
        seenByKeycloak.add(committed);
        return null;
    }

    private List<Entry> entries() {
        return owner().sql("select action, outcome, target_id, code from audit_log order by sequence")
                .query((row, number) -> new Entry(row.getString(1), row.getString(2),
                        row.getObject(3, UUID.class), row.getString(4)))
                .list();
    }

    private MvcTestResult create() {
        return mvc.post().uri("/api/admin/users")
                .header(HttpHeaders.AUTHORIZATION, bearer())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"username":"new.user","email":"new.user@example.test","firstName":"New",\
                        "lastName":"User","role":"PATIENT"}""")
                .exchange();
    }

    private MvcTestResult setRole(UUID id, String role) {
        return put(id + "/role", "{\"role\":\"" + role + "\"}");
    }

    private MvcTestResult setEnabled(UUID id, boolean enabled) {
        return put(id + "/enabled", "{\"enabled\":" + enabled + "}");
    }

    private MvcTestResult put(String path, String body) {
        return mvc.put().uri("/api/admin/users/" + path)
                .header(HttpHeaders.AUTHORIZATION, bearer())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
                .exchange();
    }

    private String bearer() {
        return "Bearer " + TestTokens.sign(TestTokens.claims(admin, "ADMIN").build());
    }

    private JdbcClient owner() {
        return TestDatabase.owner(url);
    }

    private Path headFile() {
        return TestDatabase.headFile(url);
    }
}
