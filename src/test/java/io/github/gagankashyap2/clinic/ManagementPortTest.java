package io.github.gagankashyap2.clinic;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;

/** US-13: no setting can put the management endpoints on the API port. */
class ManagementPortTest {

    @ParameterizedTest
    @ValueSource(strings = {"--MANAGEMENT_PORT=18459", "--management.server.port=18459", "--MANAGEMENT_PORT="})
    @Timeout(value = 2, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void theApplicationDoesNotStartWithOnePortForBoth(String setting) {
        String database = TestDatabase.newDatabase();

        assertThatThrownBy(() -> new SpringApplicationBuilder(SecureClinicApplication.class).run(
                "--server.port=18459",
                setting,
                "--spring.datasource.url=" + database,
                "--spring.datasource.username=" + TestDatabase.username(),
                "--spring.datasource.password=" + TestDatabase.password(),
                "--clinic.audit.head-file=" + TestDatabase.headFile(database),
                "--clinic.crypto.active-version=1",
                "--clinic.crypto.keys-json={\"1\":\"" + TestClinicalCrypto.encodedVersionOneKey() + "\"}")
                .close())
                .hasStackTraceContaining("The management port must differ from the server port");
    }
}
