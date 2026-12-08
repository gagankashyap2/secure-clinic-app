package io.github.gagankashyap2.clinic.record;

import java.security.SecureRandom;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

@Configuration
class ClinicalRecordCryptoConfiguration {

    @Bean
    KeyProvider keyProvider(
            @Value("${clinic.crypto.active-version}") int activeVersion,
            @Value("${clinic.crypto.keys-json}") String keysJson,
            JsonMapper json) {
        return EnvironmentKeyProvider.fromJson(activeVersion, keysJson, json);
    }

    @Bean
    ClinicalRecordCrypto clinicalRecordCrypto(KeyProvider keys) {
        return new ClinicalRecordCrypto(keys, new SecureRandom());
    }
}
