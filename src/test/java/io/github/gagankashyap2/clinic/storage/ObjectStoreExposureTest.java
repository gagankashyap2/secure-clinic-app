package io.github.gagankashyap2.clinic.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gagankashyap2.clinic.TestObjectStore;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * US-13: what the object store, started as the compose stack starts it, offers to another host on its
 * network. Several SeaweedFS advisories have no fixed version (GHSA-25hp-4mw7-9c75, S3 Tables, Iceberg and
 * Lance without authentication; GHSA-p983-2j86-34vj, STS credentials recoverable from the token), so this
 * asserts that what they describe is refused or absent. Run again after any change of image or start script.
 */
class ObjectStoreExposureTest {

    private static final String S3 = "http://object-store:8333";
    private static final String BUCKET = "/" + ObjectStore.BUCKET;

    private static String existing;

    @BeforeAll
    static void storeAnObject() {
        existing = BUCKET + "/" + UUID.randomUUID();
        assertThat(app("PUT", existing, "-d synthetic").status()).isEqualTo(200);
    }

    @Test
    void onlyTheS3GatewayListensBeyondLoopback() {
        var listening = Pattern.compile("^tcp\\s+\\d+\\s+\\d+\\s+(\\S+):(\\d+)\\s", Pattern.MULTILINE)
                .matcher(TestObjectStore.inStore("netstat -ltn"));
        List<Integer> open = new ArrayList<>();
        int found = 0;
        while (listening.find()) {
            found++;
            // 127.0.0.11 is Docker's name resolver.
            if (!listening.group(1).startsWith("127.")) {
                open.add(Integer.parseInt(listening.group(2)));
            }
        }

        assertThat(found).isGreaterThan(5);
        // The gateway and its gRPC port, which refuses remote callers (below).
        assertThat(open).containsExactlyInAnyOrder(8333, 18333);
    }

    /** Master, volume, filer, their gRPC ports, the catalogs, IAM, SFTP, WebDAV and the admin server. */
    @ParameterizedTest
    @ValueSource(ints = {9333, 8080, 8888, 19333, 18080, 18888, 8181, 9101, 8111, 2022, 7333, 23646})
    void noOtherServiceIsReachable(int port) {
        String code = TestObjectStore.fromNetwork(
                "curl -s -o /dev/null --max-time 5 http://object-store:" + port + "/; echo $?");

        // curl's exit code for a refused connection.
        assertThat(code.strip()).isEqualTo("7");
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET /", "GET {bucket}", "GET {object}", "PUT {object}", "DELETE {object}",
        "PUT /another-bucket", "GET /buckets", "GET /status/../{bucket}"})
    void nothingIsDoneForACallerWithoutCredentials(String request) {
        String[] parts = request.replace("{bucket}", BUCKET).replace("{object}", existing).split(" ");

        Answer answer = curl("--path-as-is -X " + parts[0] + " " + S3 + parts[1]);

        assertThat(answer.status()).isIn(403, 400);
        assertThat(app("GET", existing, "").body()).isEqualTo("synthetic");
    }

    // GHSA-25hp-4mw7-9c75.

    @ParameterizedTest
    @ValueSource(strings = {"AAAA", "clinic-app", "clinic-setup"})
    void aForgedS3TablesRequestNamingItselfAdminIsRefused(String accessKey) {
        String forged = "-H \"Authorization: AWS4-HMAC-SHA256 Credential=" + accessKey
                + "/$(date -u +%Y%m%d)/us-east-1/s3tables/aws4_request, SignedHeaders=host, Signature=00\" "
                + "-H \"x-amz-date: $(date -u +%Y%m%dT%H%M%SZ)\" -H 's3-account-id: admin' ";

        for (String request : List.of("-X GET " + S3 + "/buckets",
                "-X PUT -d '{\"name\":\"forged-tables\"}' " + S3 + "/buckets",
                "-X POST -H 'X-Amz-Target: S3Tables.ListTableBuckets' -d '{}' " + S3 + "/")) {
            Answer answer = curl(forged + request);

            assertThat(answer.status()).isEqualTo(403);
            assertThat(answer.body()).doesNotContain("tableBuckets", "arn:aws");
        }
    }

    @Test
    void theApplicationsIdentitiesCannotCreateTableBuckets() {
        for (String user : List.of(appUser(), setupUser())) {
            Answer answer = curl("--aws-sigv4 aws:amz:us-east-1:s3tables --user " + user
                    + " -H 's3-account-id: admin' -X PUT -d '{\"name\":\"a-table-bucket\"}' " + S3 + "/buckets");

            assertThat(answer.status()).isEqualTo(403);
        }
    }

    // GHSA-p983-2j86-34vj: no temporary credential is ever issued, so none can be recovered.

    @ParameterizedTest
    @ValueSource(strings = {"AssumeRole", "AssumeRoleWithWebIdentity", "AssumeRoleWithLDAPIdentity",
        "GetFederationToken", "GetSessionToken", "ListUsers", "CreateUser", "CreateAccessKey"})
    void neitherStsNorTheIamApiIsServed(String action) {
        String form = "-d 'Action=" + action + "&Version=2011-06-15&RoleArn=arn:aws:iam::000000000000:role/any"
                + "&RoleSessionName=session&Name=federated&UserName=evil&WebIdentityToken=a.b.c"
                + "&LDAPUsername=a&LDAPPassword=b' " + S3 + "/";

        for (String signature : List.of("", "--aws-sigv4 aws:amz:us-east-1:sts --user " + appUser() + " ",
                "--aws-sigv4 aws:amz:us-east-1:sts --user " + setupUser() + " ")) {
            Answer answer = curl(signature + form);

            // Not routed at all: with STS configured this would be an answer of the STS service.
            assertThat(answer.status()).isEqualTo(405);
            assertThat(answer.body()).doesNotContain("SecretAccessKey", "SessionToken");
        }
    }

    /** The gateway's gRPC port can add identities and delete objects; remote callers are turned away. */
    @ParameterizedTest
    @ValueSource(strings = {"messaging_pb.SeaweedS3IamCache/PutIdentity",
        "messaging_pb.SeaweedS3IamCache/ListPolicies",
        "s3_lifecycle_pb.SeaweedS3LifecycleInternal/LifecycleDelete"})
    void theGrpcPortRefusesAdministration(String method) {
        // PutIdentity{identity{name:"evil", credentials{"evilkey", secret}, actions:"Admin"}}
        byte[] identity = field(1, join(field(1, text("evil")),
                field(2, join(field(1, text("evilkey")), field(2, text("evil-secret-0123456789")))),
                field(3, text("Admin"))));
        byte[] message = method.endsWith("PutIdentity") ? identity : new byte[0];
        byte[] frame = join(new byte[] {0, 0, 0, 0, (byte) message.length}, message);

        String headers = TestObjectStore.fromNetwork("echo " + Base64.getEncoder().encodeToString(frame)
                + " | base64 -d > /tmp/frame; curl -s --max-time 10 --http2-prior-knowledge -D - -o /dev/null "
                + "-H 'content-type: application/grpc' -H 'te: trailers' --data-binary @/tmp/frame "
                + "http://object-store:18333/" + method);

        // UNAUTHENTICATED.
        assertThat(headers).containsPattern("(?i)grpc-status: 16");
        assertThat(curl("--aws-sigv4 aws:amz:us-east-1:s3 --user evilkey:evil-secret-0123456789 " + S3 + "/")
                .status()).isEqualTo(403);
    }

    // Least privilege of the two identities.

    @ParameterizedTest
    @ValueSource(strings = {
        "DELETE {object}",
        "DELETE {bucket}",
        "GET {bucket}?list-type=2",
        "PUT {bucket}?policy=",
        "DELETE {bucket}?policy=",
        "PUT {bucket}?acl=",
        "PUT {object}?acl=",
        "PUT {bucket}?versioning=",
        "PUT {bucket}?lifecycle=",
        "PUT {bucket}?cors=",
        "PUT {bucket}?tagging=",
        "PUT {object}?tagging=",
        "PUT {bucket}?encryption=",
        "PUT {bucket}?ownershipControls=",
        "PUT /another-bucket",
        "PUT /another-bucket/object"})
    void theApplicationsIdentityCanOnlyPutAndGet(String request) {
        String[] parts = request.replace("{bucket}", BUCKET).replace("{object}", existing).split(" ");

        Answer answer = app(parts[0], parts[1], parts[0].equals("PUT") ? "-d '<x/>'" : "");

        assertThat(answer.status()).isIn(403, 404);
        assertThat(answer.body()).containsAnyOf("AccessDenied", "NoSuchBucket");
        assertThat(app("GET", existing, "").body()).isEqualTo("synthetic");
    }

    @Test
    void deletingManyObjectsIsRefusedToo() {
        String key = existing.substring(BUCKET.length() + 1);

        Answer answer = app("POST", BUCKET + "?delete=",
                "-d '<Delete><Object><Key>" + key + "</Key></Object></Delete>'");

        assertThat(answer.body()).contains("AccessDenied").doesNotContain("<Deleted>");
        assertThat(app("GET", existing, "").body()).isEqualTo("synthetic");
    }

    @Test
    void theSetupIdentityCanOnlyCreateTheBucket() {
        for (String request : List.of("GET " + existing, "PUT " + existing, "DELETE " + existing,
                "GET " + BUCKET + "?list-type=2", "DELETE " + BUCKET, "PUT /another-bucket")) {
            String[] parts = request.split(" ");

            assertThat(signed(setupUser(), parts[0], parts[1], "").status()).isEqualTo(403);
        }
        // Repeating the migrate step is harmless.
        ObjectStore.createBucket(TestObjectStore.endpoint(), TestObjectStore.setupSecret());
        assertThat(app("GET", existing, "").body()).isEqualTo("synthetic");
    }

    // A script that wrongly starts the server never returns, so it is stopped and the test fails.
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void theStoreDoesNotStartWithoutBothSecrets() {
        for (String secrets : List.of("",
                "OBJECT_STORE_APP_SECRET=0123456789abcdef",
                "OBJECT_STORE_SETUP_SECRET=0123456789abcdef",
                "OBJECT_STORE_APP_SECRET=short OBJECT_STORE_SETUP_SECRET=0123456789abcdef",
                "OBJECT_STORE_APP_SECRET='0123456789\"abcdef' OBJECT_STORE_SETUP_SECRET=0123456789abcdef")) {
            String output = TestObjectStore.fromNetwork("echo " + script() + " | base64 -d > /tmp/script; env -i "
                    + secrets + " timeout -s KILL 20 sh /tmp/script 2>&1; echo exit=$?");

            assertThat(output.strip()).as(secrets).endsWith("exit=1");
        }
    }

    @Test
    @Timeout(value = 5, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aRestartedStoreServesAgain() throws Exception {
        try (var container = TestObjectStore.container()) {
            container.start();
            java.net.URI before = java.net.URI.create(
                    "http://" + container.getHost() + ":" + container.getMappedPort(8333));
            ObjectStore.createBucket(before, TestObjectStore.setupSecret());
            var first = new ObjectStore(before, TestObjectStore.appSecret());
            first.put("kept", "synthetic".getBytes(StandardCharsets.UTF_8));
            first.destroy();
            assertThat(container.execInContainer("ln", "/tmp/s3.json", "/tmp/previous").getExitCode()).isZero();

            container.getDockerClient().restartContainerCmd(container.getContainerId()).exec();

            assertThat(container.execInContainer("sh", "-c", "for i in $(seq 60); do "
                    + "wget -q -O /dev/null http://127.0.0.1:8333/healthz && exit 0; sleep 1; done; exit 1")
                    .getExitCode()).isZero();
            // A new file, not the old one written over: the kernel's protected_regular refuses that.
            assertThat(container.execInContainer("stat", "-c", "%h", "/tmp/previous").getStdout().strip())
                    .isEqualTo("1");
            // The published port may change with a restart.
            String port = container.getDockerClient().inspectContainerCmd(container.getContainerId()).exec()
                    .getNetworkSettings().getPorts().getBindings()
                    .get(com.github.dockerjava.api.model.ExposedPort.tcp(8333))[0].getHostPortSpec();
            var again = new ObjectStore(
                    java.net.URI.create("http://" + container.getHost() + ":" + port), TestObjectStore.appSecret());
            assertThat(readOnceReady(again, "kept")).isEqualTo("synthetic");
            again.destroy();
        }
    }

    private static String readOnceReady(ObjectStore store, String key) throws InterruptedException {
        for (int attempt = 1;; attempt++) {
            try {
                return new String(store.get(key, 100).orElseThrow(), StandardCharsets.UTF_8);
            } catch (ObjectStoreException starting) {
                if (attempt == 30) {
                    throw starting;
                }
                Thread.sleep(1000);
            }
        }
    }

    @Test
    void anUnreachableStoreEndsTheCall() throws Exception {
        // Accepts the connection and never answers.
        try (var silent = new java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())) {
            var store = new ObjectStore(java.net.URI.create("http://127.0.0.1:" + silent.getLocalPort()),
                    "0123456789abcdef");
            long started = System.nanoTime();

            assertThatThrownBy(() -> store.put("synthetic", new byte[] {1}))
                    .isInstanceOf(ObjectStoreException.class).hasNoCause();

            assertThat(java.time.Duration.ofNanos(System.nanoTime() - started).toSeconds()).isLessThan(25);
            store.destroy();
        }
    }

    private static String script() {
        try {
            return Base64.getEncoder().encodeToString(
                    java.nio.file.Files.readAllBytes(java.nio.file.Path.of("scripts/object-store.sh")));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private record Answer(int status, String body) {
    }

    private static String appUser() {
        return "clinic-app:" + TestObjectStore.appSecret();
    }

    private static String setupUser() {
        return "clinic-setup:" + TestObjectStore.setupSecret();
    }

    private static Answer app(String method, String path, String extra) {
        return signed(appUser(), method, path, extra);
    }

    private static Answer signed(String user, String method, String path, String extra) {
        return curl("--aws-sigv4 aws:amz:us-east-1:s3 --user " + user + " -H 'x-amz-content-sha256: UNSIGNED-PAYLOAD' "
                + "-X " + method + " " + extra + " '" + S3 + path + "'");
    }

    private static Answer curl(String arguments) {
        String output = TestObjectStore.fromNetwork("curl -s --max-time 10 -w '\\n%{http_code}' " + arguments);
        int last = output.lastIndexOf('\n');
        return new Answer(Integer.parseInt(output.substring(last + 1).strip()), output.substring(0, last));
    }

    private static byte[] text(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    /** A length-delimited protobuf field shorter than 128 bytes. */
    private static byte[] field(int number, byte[] value) {
        return join(new byte[] {(byte) (number << 3 | 2), (byte) value.length}, value);
    }

    private static byte[] join(byte[]... parts) {
        var all = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            all.writeBytes(part);
        }
        return all.toByteArray();
    }
}
