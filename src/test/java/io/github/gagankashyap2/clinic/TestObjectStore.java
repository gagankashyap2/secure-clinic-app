package io.github.gagankashyap2.clinic;

import io.github.gagankashyap2.clinic.storage.ObjectStore;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.UUID;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;

/**
 * One object store for the whole test run, started as the compose stack starts it: the same image, entry
 * point and start script, with random secrets. A second container on its network stands for the other
 * hosts there, so that tests see the store as the application's network does.
 */
public final class TestObjectStore {

    private static final String SETUP_SECRET = "setup-" + UUID.randomUUID();
    private static final String APP_SECRET = "app-" + UUID.randomUUID();
    private static final String SCRIPT = "/usr/local/bin/object-store.sh";

    // Not tied to a Spring context; Testcontainers removes them when the JVM exits.
    private static final Network NETWORK = Network.newNetwork();
    private static final GenericContainer<?> STORE = start();

    private static GenericContainer<?> peer;

    private TestObjectStore() {
    }

    public static void register(DynamicPropertyRegistry registry) {
        registry.add("clinic.attachments.endpoint", () -> endpoint().toString());
        registry.add("clinic.attachments.secret-key", () -> APP_SECRET);
    }

    public static URI endpoint() {
        return URI.create("http://" + STORE.getHost() + ":" + STORE.getMappedPort(8333));
    }

    public static String appSecret() {
        return APP_SECRET;
    }

    public static String setupSecret() {
        return SETUP_SECRET;
    }

    /** Runs a shell command in the store's own container. */
    public static String inStore(String command) {
        return run(STORE, command);
    }

    /** Runs a shell command in another container on the store's network, where the store is object-store. */
    public static String fromNetwork(String command) {
        return run(peer(), command);
    }

    private static String run(GenericContainer<?> container, String command) {
        try {
            return container.execInContainer("sh", "-c", command).getStdout();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static synchronized GenericContainer<?> peer() {
        if (peer == null) {
            peer = new GenericContainer<>(ComposeServices.image("object-store"))
                    .withNetwork(NETWORK)
                    .withCreateContainerCmdModifier(command -> command.withEntrypoint("sleep", "3600"));
            peer.start();
        }
        return peer;
    }

    private static GenericContainer<?> start() {
        GenericContainer<?> store = container().withNetwork(NETWORK).withNetworkAliases("object-store");
        store.start();
        ObjectStore.createBucket(
                URI.create("http://" + store.getHost() + ":" + store.getMappedPort(8333)), SETUP_SECRET);
        return store;
    }

    /** A store as the compose stack starts it, not yet started. */
    public static GenericContainer<?> container() {
        return new GenericContainer<>(ComposeServices.image("object-store"))
                .withEnv("OBJECT_STORE_SETUP_SECRET", SETUP_SECRET)
                .withEnv("OBJECT_STORE_APP_SECRET", APP_SECRET)
                .withCopyFileToContainer(MountableFile.forHostPath("scripts/object-store.sh", 0755), SCRIPT)
                .withExposedPorts(8333)
                .withCreateContainerCmdModifier(command -> command
                        .withEntrypoint(ComposeServices.list("object-store", "entrypoint").toArray(String[]::new)))
                .waitingFor(Wait.forHttp("/healthz").forPort(8333).withStartupTimeout(Duration.ofMinutes(2)));
    }
}
