package io.github.gagankashyap2.clinic.record;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

@Configuration
class ClinicalRecordCryptoConfiguration {

    @Bean
    ClinicalRecordCrypto clinicalRecordCrypto(
            @Value("${clinic.crypto.active-version}") int activeVersion,
            @Value("${clinic.crypto.keys-json}") String keysJson,
            JsonMapper json) {
        return ClinicalRecordCrypto.configured(activeVersion, keysJson, json);
    }
}
