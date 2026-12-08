package io.github.gagankashyap2.clinic.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.gagankashyap2.clinic.audit.AuditLog;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClientException;

@ExtendWith(OutputCaptureExtension.class)
class AdminUserServiceTest {

    private final KeycloakUserClient keycloak = mock(KeycloakUserClient.class);
    private final AdminUserService users = new AdminUserService(keycloak, mock(AuditLog.class));
    private final UUID id = UUID.randomUUID();

    @Test
    void failedRoleAssignmentDeletesTheNewUser() {
        var failure = new RestClientException("role assignment failed");
        when(keycloak.create(any())).thenReturn(id);
        doThrow(failure).when(keycloak).setRole(id, Role.DOCTOR);

        assertThatThrownBy(this::createDoctor).isSameAs(failure);
        verify(keycloak).delete(id);
    }

    @Test
    void failedCleanupKeepsTheOriginalErrorAndLogsOnlyIdAndStatus(CapturedOutput output) {
        var failure = new RestClientException("role assignment failed");
        when(keycloak.create(any())).thenReturn(id);
        doThrow(failure).when(keycloak).setRole(id, Role.DOCTOR);
        doThrow(new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE, "response-marker"))
                .when(keycloak).delete(id);

        assertThatThrownBy(this::createDoctor).isSameAs(failure);
        assertThat(output.getAll())
                .contains("Orphaned user " + id, "status: 503")
                .doesNotContain("response-marker", "new.doctor");
    }

    @Test
    void roleChangesForOneUserDoNotInterleave() throws InterruptedException {
        when(keycloak.find(id)).thenReturn(Optional.of(new KeycloakUserClient.ExistingUser("someone")));
        var firstInside = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var secondInside = new CountDownLatch(1);
        doAnswer(call -> {
            firstInside.countDown();
            releaseFirst.await();
            return null;
        }).when(keycloak).setRole(id, Role.DOCTOR);
        doAnswer(call -> {
            secondInside.countDown();
            return null;
        }).when(keycloak).setRole(id, Role.ADMIN);
        Thread first = Thread.ofPlatform().start(() -> users.setRole("actor", id, Role.DOCTOR));
        assertThat(firstInside.await(5, TimeUnit.SECONDS)).isTrue();

        Thread second = Thread.ofPlatform().start(() -> users.setRole("actor", id, Role.ADMIN));

        assertThat(secondInside.await(500, TimeUnit.MILLISECONDS)).isFalse();
        releaseFirst.countDown();
        assertThat(secondInside.await(5, TimeUnit.SECONDS)).isTrue();
        first.join();
        second.join();
    }

    private void createDoctor() {
        users.create("new.doctor", "new.doctor@example.test", "New", "Doctor", Role.DOCTOR);
    }
}
