package io.github.gagankashyap2.clinic.storage;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketAlreadyExistsException;
import software.amazon.awssdk.services.s3.model.BucketAlreadyOwnedByYouException;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

/**
 * The S3-compatible store of attachment ciphertext. It never sees a key or a plaintext. The bucket and the
 * two identity names match scripts/object-store.sh: the application may only put and get objects, and only
 * the one-shot migrate step may create the bucket. Nothing is ever deleted.
 */
@Component
public class ObjectStore implements DisposableBean {

    public static final String BUCKET = "clinic-attachments";
    private static final String APPLICATION = "clinic-app";
    private static final String SETUP = "clinic-setup";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(20);
    private static final int BUCKET_ATTEMPTS = 30;

    private static final Logger LOG = LoggerFactory.getLogger(ObjectStore.class);

    private final S3Client s3;

    ObjectStore(@Value("${clinic.attachments.endpoint}") URI endpoint,
            @Value("${clinic.attachments.secret-key}") String secret) {
        // Without a secret there is no client: never an anonymous one.
        this.s3 = secret.isBlank() ? null : client(endpoint, APPLICATION, secret);
    }

    public void put(String key, byte[] content) {
        try {
            required().putObject(request -> request.bucket(BUCKET).key(key), RequestBody.fromBytes(content));
        } catch (SdkException failure) {
            throw unavailable(failure);
        }
    }

    /** At most {@code maximum} bytes and one more, so that an object swapped for a huge one is not buffered. */
    public Optional<byte[]> get(String key, int maximum) {
        try (ResponseInputStream<GetObjectResponse> object =
                required().getObject(request -> request.bucket(BUCKET).key(key))) {
            byte[] content = object.readNBytes(maximum + 1);
            if (content.length > maximum) {
                object.abort();
            }
            return Optional.of(content);
        } catch (NoSuchKeyException missing) {
            return Optional.empty();
        } catch (SdkException | IOException failure) {
            throw unavailable(failure);
        }
    }

    /** For the migrate step. Waits for a store that is still starting; an existing bucket is left alone. */
    public static void createBucket(URI endpoint, String setupSecret) {
        try (S3Client setup = client(endpoint, SETUP, setupSecret)) {
            for (int attempt = 1;; attempt++) {
                try {
                    setup.createBucket(request -> request.bucket(BUCKET));
                    return;
                } catch (BucketAlreadyOwnedByYouException | BucketAlreadyExistsException present) {
                    return;
                } catch (SdkException failure) {
                    if (attempt == BUCKET_ATTEMPTS) {
                        throw new IllegalStateException(
                                "The attachment bucket could not be created: " + failure.getClass().getSimpleName());
                    }
                    pause();
                }
            }
        }
    }

    @Override
    public void destroy() {
        if (s3 != null) {
            s3.close();
        }
    }

    private S3Client required() {
        if (s3 == null) {
            LOG.error("The object store is not configured");
            throw new ObjectStoreException();
        }
        return s3;
    }

    private static ObjectStoreException unavailable(Exception failure) {
        // The type only: the message of a store error can name the object.
        LOG.error("Object store request failed: {}", failure.getClass().getSimpleName());
        return new ObjectStoreException();
    }

    private static S3Client client(URI endpoint, String accessKey, String secret) {
        return S3Client.builder()
                .endpointOverride(endpoint)
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secret)))
                .forcePathStyle(true)
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .httpClientBuilder(UrlConnectionHttpClient.builder()
                        .connectionTimeout(CONNECT_TIMEOUT)
                        .socketTimeout(READ_TIMEOUT))
                .overrideConfiguration(configuration -> configuration.apiCallTimeout(CALL_TIMEOUT))
                .build();
    }

    private static void pause() {
        try {
            Thread.sleep(2000);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while creating the attachment bucket");
        }
    }
}
