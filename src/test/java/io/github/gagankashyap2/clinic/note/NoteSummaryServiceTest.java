package io.github.gagankashyap2.clinic.note;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class NoteSummaryServiceTest {

    @Test
    void refusesACallWhileTenAreRunning() throws Exception {
        CountDownLatch running = new CountDownLatch(10);
        CountDownLatch finish = new CountDownLatch(1);
        var service = service((prompt, note) -> {
            running.countDown();
            try {
                assertThat(finish.await(30, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return "Cough";
        });

        try (ExecutorService doctors = Executors.newFixedThreadPool(10)) {
            try {
                for (int i = 0; i < 10; i++) {
                    String doctor = "doctor-" + i;
                    doctors.submit(() -> service.summarize(doctor, "Cough"));
                }
                assertThat(running.await(30, TimeUnit.SECONDS)).isTrue();

                // Refused calls do not count toward the doctor's limit of five a minute.
                for (int i = 0; i < 6; i++) {
                    // Another thread, so that a missing limit fails the test instead of blocking it.
                    assertRefused(() -> CompletableFuture.supplyAsync(() -> service.summarize("waiting", "Cough"))
                            .orTimeout(5, TimeUnit.SECONDS).join(), HttpStatus.SERVICE_UNAVAILABLE);
                }
            } finally {
                finish.countDown();
            }
        }
        assertThat(service.summarize("waiting", "Cough").summary()).isEqualTo("Cough");
    }

    @Test
    void failedCallsFreeTheirPlaceAndCountTowardTheQuota() {
        var service = service((prompt, note) -> {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Summary service failed");
        });

        for (int i = 0; i < 3; i++) {
            String doctor = "doctor-" + i;
            for (int call = 0; call < 5; call++) {
                assertRefused(() -> service.summarize(doctor, "Cough"), HttpStatus.BAD_GATEWAY);
            }
            assertRefused(() -> service.summarize(doctor, "Cough"), HttpStatus.TOO_MANY_REQUESTS);
        }
    }

    private static NoteSummaryService service(LlmClient llm) {
        return new NoteSummaryService(llm, new SummaryRateLimiter(), "true", "fake-model", "fake-key");
    }

    private static void assertRefused(ThrowingCallable call, HttpStatus status) {
        assertThatThrownBy(call).satisfies(thrown -> {
            Throwable refusal = thrown instanceof CompletionException ? thrown.getCause() : thrown;
            assertThat(refusal).isInstanceOfSatisfying(ResponseStatusException.class,
                    answered -> assertThat(answered.getStatusCode()).isEqualTo(status));
        });
    }

    @ParameterizedTest
    @CsvSource({
            "false, fake-model, fake-key",
            "'', fake-model, fake-key",
            "yes, fake-model, fake-key",
            "true, '', fake-key",
            "true, fake-model, ''",
            "true, fake-model, '  '"})
    void isUnavailableUnlessEnabledAndConfigured(String enabled, String model, String key) {
        LlmClient llm = mock(LlmClient.class);
        var service = new NoteSummaryService(llm, new SummaryRateLimiter(), enabled, model, key);

        assertRefused(() -> service.summarize("doctor", "Cough"), HttpStatus.SERVICE_UNAVAILABLE);
        verifyNoInteractions(llm);
    }
}
