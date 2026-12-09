package io.github.gagankashyap2.clinic.record;

import static io.github.gagankashyap2.clinic.record.ClinicalFixtures.bearer;
import static io.github.gagankashyap2.clinic.record.ClinicalFixtures.noteRequest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import io.github.gagankashyap2.clinic.TestClinicalCrypto;
import io.github.gagankashyap2.clinic.TestDatabase;
import io.github.gagankashyap2.clinic.TestObjectStore;
import io.github.gagankashyap2.clinic.TestTokens;
import io.github.gagankashyap2.clinic.storage.ObjectStore;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** US-12: attachments are encrypted before they are stored, follow the consent rules and are limited. */
// Pinned: log levels set by another test class otherwise carry over within the same JVM.
@SpringBootTest(properties = "logging.level.org.springframework.web=INFO")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class AttachmentTest extends AccessTestBase {

    private static final int MAX = 5 * 1024 * 1024;
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'};
    private static final byte[] JPEG = {(byte) 0xff, (byte) 0xd8, (byte) 0xff};

    @MockitoSpyBean
    private ObjectStore store;

    @Autowired
    private AttachmentRepository attachments;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TestTokens.register(registry);
        TestDatabase.registerNew(registry);
        TestClinicalCrypto.registerVersionTwo(registry);
        TestObjectStore.register(registry);
    }

    @AfterEach
    void repair() throws IOException {
        owner().sql("alter table audit_log drop constraint if exists refuse_all").update();
        Files.deleteIfExists(temporaryHead());
    }

    // US-12: files are encrypted before they reach object storage.

    @Test
    void neitherTheStoreNorTheDatabaseHoldsThePlaintext() {
        // The search below finds what is stored unencrypted, so its finding nothing means something.
        String control = "unencrypted-control-" + UUID.randomUUID();
        store.put("control-" + UUID.randomUUID(), control.getBytes(StandardCharsets.UTF_8));
        assertThat(filesOfTheStoreContaining(control)).isNotBlank();
        String marker = "attachment-marker-" + UUID.randomUUID();
        byte[] file = pdf(marker);

        UUID id = created(upload(file));

        assertThat(filesOfTheStoreContaining(marker)).isBlank();
        byte[] stored = object(id);
        assertThat(stored).hasSize(file.length + 16);
        assertThat(new String(stored, StandardCharsets.ISO_8859_1)).doesNotContain(marker, "%PDF");
        Map<String, Object> row = sql.sql("select * from attachments").query().singleRow();
        // No file name and no hash of the content.
        assertThat(row.keySet()).containsExactlyInAnyOrder("id", "patient_id", "doctor_id", "appointment_id",
                "idempotency_key", "created_at", "key_version", "wrapped_dek_nonce", "wrapped_dek_ciphertext",
                "content_nonce", "content_type", "size_bytes");
        assertThat(row.values()).noneMatch(value -> value instanceof byte[] bytes
                && new String(bytes, StandardCharsets.ISO_8859_1).contains(marker));
        assertThat(row).containsEntry("id", id).containsEntry("content_type", "application/pdf")
                .containsEntry("size_bytes", file.length);
        assertThat(download(patient, "PATIENT", "/api/attachments/" + id)).isEqualTo(file);
    }

    @Test
    void aSwappedAlteredOrMovedFileIsNeverReturned() {
        UUID first = created(upload(pdf("first-marker")));
        UUID second = created(upload(pdf("other-marker")));
        byte[] original = object(first);
        String path = "/api/attachments/" + first;

        store.put(first.toString(), object(second));
        assertDamaged(get(patient, "PATIENT", path));
        byte[] flipped = original.clone();
        flipped[flipped.length / 2] ^= 1;
        store.put(first.toString(), flipped);
        assertDamaged(get(patient, "PATIENT", path));
        store.put(first.toString(), Arrays.copyOf(original, original.length - 1));
        assertDamaged(get(patient, "PATIENT", path));
        store.put(first.toString(), Arrays.copyOf(original, original.length + MAX));
        assertDamaged(get(patient, "PATIENT", path));
        store.put(first.toString(), original);
        assertThat(get(patient, "PATIENT", path)).hasStatusOk();

        // Everything that decrypts the other file, moved along with its object: the id still does not match.
        store.put(first.toString(), object(second));
        owner().sql("update attachments a set wrapped_dek_nonce = b.wrapped_dek_nonce, "
                        + "wrapped_dek_ciphertext = b.wrapped_dek_ciphertext, content_nonce = b.content_nonce, "
                        + "size_bytes = b.size_bytes from attachments b where a.id = :first and b.id = :second")
                .param("first", first)
                .param("second", second)
                .update();
        assertDamaged(get(patient, "PATIENT", path));

        // A file moved to another patient does not open for that patient.
        UUID stranger = UUID.randomUUID();
        owner().sql("update attachments set patient_id = :other where id = :id")
                .param("other", stranger)
                .param("id", second)
                .update();
        assertDamaged(get(stranger, "PATIENT", "/api/attachments/" + second));

        // A row whose object is gone.
        UUID elsewhere = UUID.randomUUID();
        owner().sql("update attachments set id = :new where id = :id")
                .param("new", elsewhere)
                .param("id", second)
                .update();
        assertDamaged(get(stranger, "PATIENT", "/api/attachments/" + elsewhere));
    }

    @Test
    void anOldFileMovesToTheNewKeyWithItsObjectUnchanged() {
        var versionOne = new ClinicalRecordCrypto(
                new EnvironmentKeyProvider(1, TestClinicalCrypto.keyBytes()), new SecureRandom());
        UUID id = UUID.randomUUID();
        byte[] file = pdf("old-key-marker");
        var envelope = versionOne.encryptContent(RecordType.ATTACHMENT, id, patient, file);
        store.put(id.toString(), envelope.fields().get(ClinicalRecordCrypto.CONTENT).ciphertext());
        attachments.saveAndFlush(new Attachment(id, patient, doctor, appointment, UUID.randomUUID(), Instant.now(),
                envelope, FileType.PDF, file.length));
        byte[] before = object(id);
        clearInvocations(store);

        assertThat(post(admin, "ADMIN", "/api/admin/clinical-records/rotate", UUID.randomUUID(), ""))
                .hasStatusOk().bodyJson().isLenientlyEqualTo("{\"rotated\":1,\"failed\":0}");

        assertThat(sql.sql("select key_version from attachments").query(Integer.class).single()).isEqualTo(2);
        verify(store, never()).put(any(), any());
        assertThat(object(id)).isEqualTo(before);
        assertThat(download(patient, "PATIENT", "/api/attachments/" + id)).isEqualTo(file);
    }

    // US-12: the same consent rules apply as for notes.

    @Test
    void aDoctorReadsFilesOnlyWhileThePatientAgrees() {
        UUID id = created(upload(pdf("consent-marker")));
        String ofPatient = "/api/doctor/patients/" + patient + "/attachments";
        // Neither a grant by someone else nor a grant to someone else counts.
        owner().sql("insert into consent values (:patient, :doctor, now())")
                .param("patient", UUID.randomUUID())
                .param("doctor", doctor)
                .update();
        assertThat(grant(UUID.randomUUID())).hasStatus(204);

        // Consent is checked before the file, so a missing one looks the same.
        for (String path : List.of(ofPatient, ofPatient + "/" + id, ofPatient + "/" + UUID.randomUUID())) {
            assertRefused(get(doctor, "DOCTOR", path));
        }
        assertThat(grant(doctor)).hasStatus(204);
        assertThat(get(doctor, "DOCTOR", ofPatient)).hasStatusOk().bodyJson()
                .isLenientlyEqualTo("[{\"id\":\"" + id + "\",\"contentType\":\"application/pdf\"}]");
        assertThat(get(doctor, "DOCTOR", ofPatient + "/" + id)).hasStatusOk().bodyText().contains("consent-marker");
        assertThat(get(doctor, "DOCTOR", ofPatient + "/" + UUID.randomUUID())).hasStatus(404);

        assertThat(revoke(doctor)).hasStatus(204);
        assertRefused(get(doctor, "DOCTOR", ofPatient));
        assertRefused(get(doctor, "DOCTOR", ofPatient + "/" + id));
    }

    @Test
    void aPatientGetsOnlyTheirOwnFiles() {
        UUID id = created(upload(pdf("own-marker")));
        UUID stranger = UUID.randomUUID();

        assertThat(get(stranger, "PATIENT", "/api/attachments")).hasStatusOk().bodyText().isEqualTo("[]");
        assertThat(get(stranger, "PATIENT", "/api/attachments/" + id)).hasStatus(404)
                .bodyText().doesNotContain("own-marker");
        assertThat(get(patient, "PATIENT", "/api/attachments")).hasStatusOk().bodyJson()
                .isLenientlyEqualTo("[{\"id\":\"" + id + "\"}]");
        // Admins have no normal way to a file.
        assertThat(get(admin, "ADMIN", "/api/attachments/" + id)).hasStatus(403);
        assertThat(get(admin, "ADMIN", "/api/doctor/patients/" + patient + "/attachments/" + id)).hasStatus(403);
    }

    @Test
    void aGrantDoesNotReachAnotherPatientsFileThroughThisPatientsPath() {
        UUID other = UUID.randomUUID();
        UUID theirs = ClinicalFixtures.appointment(sql, doctor, other, "ACCEPTED");
        UUID theirFile = created(upload(doctor, other, theirs, UUID.randomUUID(), pdf("their-marker")));
        assertThat(grant(doctor)).hasStatus(204);

        assertThat(get(doctor, "DOCTOR", "/api/doctor/patients/" + patient + "/attachments/" + theirFile))
                .hasStatus(404).bodyText().doesNotContain("their-marker");
    }

    @Test
    void attachingNeedsTheDoctorsOwnAcceptedAppointment() {
        UUID requested = ClinicalFixtures.appointment(sql, doctor, patient, "REQUESTED");
        UUID otherDoctors = ClinicalFixtures.appointment(sql, UUID.randomUUID(), patient, "ACCEPTED");
        UUID closed = ClinicalFixtures.appointment(sql, doctor, patient, "ACCEPTED",
                Instant.now().minusSeconds(3600 * 30), Instant.now().minusSeconds(3600 * 25));
        clearInvocations(store);

        for (UUID refused : List.of(requested, otherDoctors, closed, UUID.randomUUID())) {
            assertThat(upload(doctor, patient, refused, UUID.randomUUID(), pdf("refused"))).hasStatus(404);
        }
        assertThat(upload(doctor, UUID.randomUUID(), appointment, UUID.randomUUID(), pdf("refused"))).hasStatus(404);

        verify(store, never()).put(any(), any());
        assertThat(count()).isZero();
        assertThat(entries()).hasSize(5).allSatisfy(entry -> {
            assertThat(entry.action()).isEqualTo("ATTACHMENT_WRITE");
            assertThat(entry.outcome()).isEqualTo("DENIED");
            assertThat(entry.code()).isEqualTo("NO_APPOINTMENT");
        });
    }

    @Test
    void everyAccessAndRefusalIsRecorded() {
        UUID key = UUID.randomUUID();
        UUID id = created(upload(doctor, patient, appointment, key, pdf("recorded")));
        assertThat(upload(doctor, patient, appointment, key, pdf("recorded"))).hasStatus(201);
        String ofPatient = "/api/doctor/patients/" + patient + "/attachments";
        assertThat(get(patient, "PATIENT", "/api/attachments")).hasStatusOk();
        assertThat(get(patient, "PATIENT", "/api/attachments/" + id)).hasStatusOk();
        assertThat(get(doctor, "DOCTOR", ofPatient)).hasStatus(403);
        assertThat(get(doctor, "DOCTOR", ofPatient + "/" + id)).hasStatus(403);
        assertThat(grant(doctor)).hasStatus(204);
        assertThat(get(doctor, "DOCTOR", ofPatient)).hasStatusOk();
        assertThat(get(doctor, "DOCTOR", ofPatient + "/" + id)).hasStatusOk();
        UUID unknown = UUID.randomUUID();
        assertThat(get(patient, "PATIENT", "/api/attachments/" + unknown)).hasStatus(404);

        assertThat(entries()).containsExactly(
                byDoctor("ATTACHMENT_WRITE", "ALLOWED", id, null),
                byDoctor("ATTACHMENT_WRITE", "ALLOWED", id, "REPLAY"),
                byPatient("ATTACHMENT_LIST", "ALLOWED", null, null),
                byPatient("ATTACHMENT_READ", "ALLOWED", id, null),
                byDoctor("ATTACHMENT_LIST", "DENIED", null, "NO_CONSENT"),
                byDoctor("ATTACHMENT_READ", "DENIED", id, "NO_CONSENT"),
                new Entry(patient, "PATIENT", "CONSENT_GRANT", "ALLOWED", patient, doctor, null, 1),
                byDoctor("ATTACHMENT_LIST", "ALLOWED", null, null),
                byDoctor("ATTACHMENT_READ", "ALLOWED", id, null),
                byPatient("ATTACHMENT_READ", "DENIED", unknown, "NO_RECORD"));
        assertThat(head()).isEqualTo(newestEntryAsHead());
    }

    @Test
    void refusalsByTheRoleRulesNameTheAttachmentRoute() {
        UUID id = UUID.randomUUID();
        String ofPatient = "/api/doctor/patients/" + patient + "/attachments";
        assertThat(mvc.post().uri(uploadPath(patient, appointment))
                .header(HttpHeaders.AUTHORIZATION, bearer(patient, "PATIENT"))
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .content(pdf("refused"))).hasStatus(403);
        assertThat(get(admin, "ADMIN", "/api/attachments")).hasStatus(403);
        assertThat(get(admin, "ADMIN", "/api/attachments/" + id)).hasStatus(403);
        assertThat(get(patient, "PATIENT", ofPatient)).hasStatus(403);
        assertThat(get(patient, "PATIENT", ofPatient + "/" + id)).hasStatus(403);
        assertThat(post(doctor, "DOCTOR", breakGlassFile(id), UUID.randomUUID(), reason())).hasStatus(403);

        assertThat(entries()).containsExactly(
                new Entry(patient, "PATIENT", "ATTACHMENT_WRITE", "DENIED", null, null, "ROLE", 1),
                new Entry(admin, "ADMIN", "ATTACHMENT_LIST", "DENIED", null, null, "ROLE", 1),
                new Entry(admin, "ADMIN", "ATTACHMENT_READ", "DENIED", null, id, "ROLE", 1),
                new Entry(patient, "PATIENT", "ATTACHMENT_LIST", "DENIED", patient, null, "ROLE", 1),
                new Entry(patient, "PATIENT", "ATTACHMENT_READ", "DENIED", patient, id, "ROLE", 1),
                new Entry(doctor, "DOCTOR", "BREAK_GLASS", "DENIED", patient, id, "ROLE", 1));
    }

    @Test
    void nothingIsReturnedOrKeptWithoutAnAuditEntry() {
        UUID id = created(upload(pdf("audited-marker")));
        assertThat(grant(doctor)).hasStatus(204);
        int before = entries().size();
        owner().sql("alter table audit_log add constraint refuse_all check (false) not valid").update();
        String ofPatient = "/api/doctor/patients/" + patient + "/attachments";

        assertUnavailable(get(patient, "PATIENT", "/api/attachments"));
        assertUnavailable(get(patient, "PATIENT", "/api/attachments/" + id));
        assertUnavailable(get(doctor, "DOCTOR", ofPatient));
        assertUnavailable(get(doctor, "DOCTOR", ofPatient + "/" + id));
        assertUnavailable(breakGlass("synthetic emergency"));
        assertUnavailable(post(admin, "ADMIN", breakGlassFile(id), UUID.randomUUID(), reason()));

        assertThat(entries()).hasSize(before);
        assertThat(sql.sql("select count(*) from break_glass").query(Long.class).single()).isZero();
    }

    /** The store is written before the transaction commits, so a failed commit leaves an object behind. */
    @Test
    void aFailedWriteLeavesAnObjectThatNothingCanRead() {
        owner().sql("alter table audit_log add constraint refuse_all check (false) not valid").update();
        clearInvocations(store);

        assertUnavailable(upload(pdf("orphan-marker")));

        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(store).put(key.capture(), any());
        assertThat(count()).isZero();
        // Not deleted, and without its row there is no data key for it.
        assertThat(store.get(key.getValue(), MAX)).isPresent();
        assertThat(filesOfTheStoreContaining("orphan-marker")).isBlank();
        owner().sql("alter table audit_log drop constraint refuse_all").update();
        assertThat(get(patient, "PATIENT", "/api/attachments/" + key.getValue())).hasStatus(404);
    }

    /** The head is written after the commit, so the file must still be there when that fails. */
    @Test
    void aFileCommittedBeforeTheHeadFailedIsStillWhole() throws IOException {
        created(upload(pdf("first")));
        UUID key = UUID.randomUUID();
        byte[] file = pdf("head-marker");
        Files.createDirectory(temporaryHead());

        assertUnavailable(upload(doctor, patient, appointment, key, file));

        Files.delete(temporaryHead());
        UUID id = created(upload(doctor, patient, appointment, key, file));
        assertThat(count()).isEqualTo(2);
        assertThat(download(patient, "PATIENT", "/api/attachments/" + id)).isEqualTo(file);
    }

    @Test
    void aRepeatedUploadReturnsTheSameFileAndAKeyIsUsedOnce() {
        UUID key = UUID.randomUUID();
        byte[] file = pdf("replay-marker");
        UUID id = created(upload(doctor, patient, appointment, key, file));
        clearInvocations(store);

        assertThat(created(upload(doctor, patient, appointment, key, file))).isEqualTo(id);
        assertThat(upload(doctor, patient, appointment, key, pdf("changed-marker"))).hasStatus(422);
        UUID second = ClinicalFixtures.appointment(sql, doctor, patient, "ACCEPTED");
        assertThat(upload(doctor, patient, second, key, file)).hasStatus(422);
        // One key per doctor across all kinds of record.
        String prescription = ClinicalFixtures.prescriptionRequest(patient, appointment, "m", "d", "i");
        String note = noteRequest(patient, appointment, "synthetic");
        assertThat(post(doctor, "DOCTOR", "/api/notes", key, note)).hasStatus(422);
        assertThat(post(doctor, "DOCTOR", "/api/prescriptions", key, prescription)).hasStatus(422);
        UUID noteKey = UUID.randomUUID();
        assertThat(post(doctor, "DOCTOR", "/api/notes", noteKey, note)).hasStatus(201);
        assertThat(upload(doctor, patient, appointment, noteKey, file)).hasStatus(422);
        UUID prescriptionKey = UUID.randomUUID();
        assertThat(post(doctor, "DOCTOR", "/api/prescriptions", prescriptionKey, prescription)).hasStatus(201);
        assertThat(upload(doctor, patient, appointment, prescriptionKey, file)).hasStatus(422);

        verify(store, never()).put(any(), any());
        assertThat(count()).isEqualTo(1);
    }

    // US-11 for files: listed by an emergency read, and one at a time with a reason of its own.

    @Test
    void anEmergencyReadListsFilesAndReturnsOneWithItsOwnReasonAndEntry() {
        byte[] file = pdf("emergency-file-marker");
        UUID id = created(upload(file));

        MvcTestResult list = breakGlass("synthetic emergency");
        assertThat(list).hasStatusOk().bodyJson()
                .isLenientlyEqualTo("{\"attachments\":[{\"id\":\"" + id + "\",\"size\":" + file.length + "}]}");
        assertThat(list).bodyText().doesNotContain("emergency-file-marker");
        for (String body : List.of("{}", "{\"reason\":\"too short\"}", "{\"reason\":\"             \"}")) {
            assertThat(post(admin, "ADMIN", breakGlassFile(id), UUID.randomUUID(), body)).hasStatus(400)
                    .bodyText().doesNotContain("emergency-file-marker");
        }
        assertThat(post(admin, "ADMIN", breakGlassFile(UUID.randomUUID()), UUID.randomUUID(), reason()))
                .hasStatus(404);
        int before = entries().size();

        MvcTestResult read = post(admin, "ADMIN", breakGlassFile(id), UUID.randomUUID(), reason());

        assertThat(read).hasStatusOk();
        assertDownloadHeaders(read, "application/pdf", "attachment-" + id + ".pdf");
        assertThat(read.getResponse().getContentAsByteArray()).isEqualTo(file);
        UUID access = sql.sql("select id from break_glass order by created_at desc limit 1")
                .query(UUID.class).single();
        List<Entry> recorded = entries().subList(before, entries().size());
        assertThat(recorded).extracting(Entry::action).containsExactly("BREAK_GLASS", "ATTACHMENT_READ");
        assertThat(recorded).extracting(Entry::target).containsExactly(access, id);
        assertThat(recorded).allSatisfy(entry -> {
            assertThat(entry.actor()).isEqualTo(admin);
            assertThat(entry.patient()).isEqualTo(patient);
            assertThat(entry.outcome()).isEqualTo("ALLOWED");
        });
        assertThat(sql.sql("select count(distinct correlation_id) from audit_log where sequence > :before")
                .param("before", before).query(Long.class).single()).isEqualTo(1);
        // The patient sees both accesses.
        assertThat(get(patient, "PATIENT", "/api/break-glass")).hasStatusOk().bodyJson()
                .extractingPath("$.length()").isEqualTo(2);
        assertThat(get(admin, "ADMIN", "/api/admin/audit/verify")).bodyJson()
                .extractingPath("$.valid").isEqualTo(true);
    }

    // US-12: file size and type are limited.

    @Test
    void aFileOfFiveMebibytesIsAcceptedAndOneByteMoreIsNot() {
        byte[] largest = Arrays.copyOf(pdf("large"), MAX);
        UUID id = created(upload(largest));
        assertThat(download(patient, "PATIENT", "/api/attachments/" + id)).isEqualTo(largest);
        clearInvocations(store);

        MvcTestResult tooLarge = upload(Arrays.copyOf(pdf("larger"), MAX + 1));

        assertThat(tooLarge).hasStatus(413).bodyJson()
                .isLenientlyEqualTo("{\"detail\":\"Request body is too large\"}");
        verify(store, never()).put(any(), any());
        assertThat(count()).isEqualTo(1);
        // The larger limit belongs to this route alone.
        String oversized = "{\"reason\":\"synthetic emergency\"}" + " ".repeat(20_000);
        assertThat(post(admin, "ADMIN", breakGlassFile(id), UUID.randomUUID(), oversized)).hasStatus(413);
        assertThat(post(doctor, "DOCTOR", "/api/slots", UUID.randomUUID(), " ".repeat(20_000))).hasStatus(413);
    }

    @ParameterizedTest
    @ValueSource(strings = {"pdf", "png", "jpg"})
    void theTypeComesFromTheLeadingBytesAndTheDownloadIsNeverShownByABrowser(String extension) {
        byte[] file = switch (extension) {
            case "png" -> concat(PNG, "synthetic-image");
            case "jpg" -> concat(JPEG, "synthetic-image");
            default -> pdf("synthetic");
        };
        String type = switch (extension) {
            case "png" -> "image/png";
            case "jpg" -> "image/jpeg";
            default -> "application/pdf";
        };
        // What the caller says about the file is ignored.
        UUID id = created(mvc.post().uri(uploadPath(patient, appointment))
                .header(HttpHeaders.AUTHORIZATION, bearer(doctor, "DOCTOR"))
                .header("Idempotency-Key", UUID.randomUUID())
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"evil-name.html\"")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .content(file)
                .exchange());
        assertThat(grant(doctor)).hasStatus(204);

        for (MvcTestResult result : List.of(get(patient, "PATIENT", "/api/attachments/" + id),
                get(doctor, "DOCTOR", "/api/doctor/patients/" + patient + "/attachments/" + id))) {
            assertThat(result).hasStatusOk();
            assertDownloadHeaders(result, type, "attachment-" + id + "." + extension);
            assertThat(result.getResponse().getContentAsByteArray()).isEqualTo(file);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "<html><script>alert(1)</script>", "GIF89a-synthetic", "PK\u0003\u0004zip",
        " %PDF-1.7 not at the start", "%PD", "MZ-synthetic", "<svg xmlns='http://www.w3.org/2000/svg'/>"})
    void anotherTypeIsRefusedWhateverItClaims(String content) {
        clearInvocations(store);

        MvcTestResult result = mvc.post().uri(uploadPath(patient, appointment))
                .header(HttpHeaders.AUTHORIZATION, bearer(doctor, "DOCTOR"))
                .header("Idempotency-Key", UUID.randomUUID())
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"scan.pdf\"")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .content(content.getBytes(StandardCharsets.ISO_8859_1))
                .exchange();

        assertThat(result).hasStatus(415).bodyJson().isLenientlyEqualTo("{\"detail\":\"Unsupported file type\"}");
        verify(store, never()).put(any(), any());
        assertThat(count()).isZero();
    }

    @Test
    void onlyRawBytesWithAKeyAndBothIdsAreRead() {
        for (MediaType type : List.of(MediaType.APPLICATION_PDF, MediaType.MULTIPART_FORM_DATA,
                MediaType.APPLICATION_JSON)) {
            assertThat(mvc.post().uri(uploadPath(patient, appointment))
                    .header(HttpHeaders.AUTHORIZATION, bearer(doctor, "DOCTOR"))
                    .header("Idempotency-Key", UUID.randomUUID())
                    .contentType(type)
                    .content(pdf("synthetic"))).hasStatus(415);
        }
        for (String path : List.of("/api/attachments", "/api/attachments?patientId=" + patient,
                "/api/attachments?patientId=marker&appointmentId=" + appointment)) {
            assertThat(mvc.post().uri(path)
                    .header(HttpHeaders.AUTHORIZATION, bearer(doctor, "DOCTOR"))
                    .header("Idempotency-Key", UUID.randomUUID())
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .content(pdf("synthetic"))).hasStatus(400).bodyJson()
                    .isLenientlyEqualTo("{\"detail\":\"Invalid request\"}");
        }
        assertThat(count()).isZero();
    }

    /** Each file is held in memory whole, so only four are handled at once. */
    @Test
    void aFifthFileAtOnceIsTurnedAway() throws Exception {
        UUID id = created(upload(pdf("busy")));
        CountDownLatch holding = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> {
            holding.countDown();
            assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
            return call.callRealMethod();
        }).when(store).put(any(), any());

        try (ExecutorService executor = Executors.newFixedThreadPool(4)) {
            List<Future<MvcTestResult>> uploads = new ArrayList<>();
            try {
                for (int i = 0; i < 4; i++) {
                    UUID otherDoctor = UUID.randomUUID();
                    UUID booked = ClinicalFixtures.appointment(sql, otherDoctor, patient, "ACCEPTED");
                    uploads.add(executor.submit(
                            () -> upload(otherDoctor, patient, booked, UUID.randomUUID(), pdf("held"))));
                }
                assertThat(holding.await(20, TimeUnit.SECONDS)).isTrue();

                assertThat(get(patient, "PATIENT", "/api/attachments/" + id)).hasStatus(503).bodyJson()
                        .isLenientlyEqualTo("{\"detail\":\"Service temporarily unavailable\"}");
                // An encoded path is the same route.
                assertThat(mvc.get().uri(URI.create("/api/%61ttachments/" + id))
                        .header(HttpHeaders.AUTHORIZATION, bearer(patient, "PATIENT"))).hasStatus(503);
                // Other requests are not held up.
                assertThat(get(patient, "PATIENT", "/api/attachments")).hasStatusOk();
            } finally {
                release.countDown();
            }
            for (Future<MvcTestResult> upload : uploads) {
                assertThat(upload.get()).hasStatus(201);
            }
        }
        assertThat(get(patient, "PATIENT", "/api/attachments/" + id)).hasStatusOk();
    }

    @Test
    void theDownloadTypeFollowsTheContentNotTheStoredColumn() {
        UUID id = created(upload(pdf("column-marker")));
        owner().sql("update attachments set content_type = 'image/png' where id = :id").param("id", id).update();

        MvcTestResult result = get(patient, "PATIENT", "/api/attachments/" + id);

        assertThat(result).hasStatusOk();
        assertDownloadHeaders(result, "application/pdf", "attachment-" + id + ".pdf");
    }

    @Test
    void aGrantDoesNotMakeAnotherRoleADoctor() {
        UUID id = created(upload(pdf("role-marker")));
        String ofPatient = "/api/doctor/patients/" + patient + "/attachments";
        // Rows that would satisfy the consent check, so that only the role rule can refuse these callers.
        for (UUID caller : List.of(admin, patient)) {
            owner().sql("insert into consent values (:patient, :caller, now())")
                    .param("patient", patient)
                    .param("caller", caller)
                    .update();
        }

        for (String path : List.of(ofPatient, ofPatient + "/" + id)) {
            assertRefused(get(admin, "ADMIN", path));
            assertRefused(get(patient, "PATIENT", path));
        }
    }

    @Test
    void aRevocationDoesNotWaitForASlowStoreAndTheHeldReadIsRefused() throws Exception {
        UUID id = created(upload(pdf("held-marker")));
        assertThat(grant(doctor)).hasStatus(204);
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> {
            holding.countDown();
            assertThat(release.await(20, TimeUnit.SECONDS)).isTrue();
            return call.callRealMethod();
        }).when(store).get(any(), anyInt());

        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<MvcTestResult> read;
            try {
                read = executor.submit(
                        () -> get(doctor, "DOCTOR", "/api/doctor/patients/" + patient + "/attachments/" + id));
                assertThat(holding.await(20, TimeUnit.SECONDS)).isTrue();

                assertThat(mvc.delete().uri("/api/consents/" + doctor)
                        .header(HttpHeaders.AUTHORIZATION, bearer(patient, "PATIENT"))).hasStatus(204);
            } finally {
                release.countDown();
            }
            MvcTestResult held = read.get(30, TimeUnit.SECONDS);
            assertRefused(held);
            assertThat(held).bodyText().doesNotContain("held-marker", "%PDF");
        }
        assertThat(entries()).last().isEqualTo(byDoctor("ATTACHMENT_READ", "DENIED", id, "NO_CONSENT"));
    }

    @Test
    void theStoreIsReadOnlyForThoseAllowedAndOutsideAnyTransaction() {
        UUID id = created(upload(pdf("outside-marker")));
        List<Boolean> inTransaction = new ArrayList<>();
        doAnswer(call -> {
            inTransaction.add(TransactionSynchronizationManager.isActualTransactionActive());
            return call.callRealMethod();
        }).when(store).get(any(), anyInt());
        String ofDoctor = "/api/doctor/patients/" + patient + "/attachments/" + id;

        assertRefused(get(doctor, "DOCTOR", ofDoctor));
        assertThat(get(UUID.randomUUID(), "PATIENT", "/api/attachments/" + id)).hasStatus(404);
        assertThat(post(admin, "ADMIN", breakGlassFile(id), UUID.randomUUID(), "{\"reason\":\"short\"}"))
                .hasStatus(400);
        assertThat(inTransaction).isEmpty();

        assertThat(grant(doctor)).hasStatus(204);
        assertThat(get(doctor, "DOCTOR", ofDoctor)).hasStatusOk();
        assertThat(get(patient, "PATIENT", "/api/attachments/" + id)).hasStatusOk();
        assertThat(post(admin, "ADMIN", breakGlassFile(id), UUID.randomUUID(), reason())).hasStatusOk();
        assertThat(inTransaction).containsExactly(false, false, false);
    }

    private static void assertDownloadHeaders(MvcTestResult result, String type, String filename) {
        var response = result.getResponse();
        assertThat(response.getHeader(HttpHeaders.CONTENT_TYPE)).isEqualTo(type);
        assertThat(response.getHeaders(HttpHeaders.CONTENT_DISPOSITION))
                .containsExactly("attachment; filename=\"" + filename + "\"");
        assertThat(response.getHeaders("X-Content-Type-Options")).containsExactly("nosniff");
        assertThat(response.getHeaders(HttpHeaders.CACHE_CONTROL)).containsExactly("no-store");
        assertThat(response.getHeaders("Content-Security-Policy")).containsExactly("sandbox");
    }

    private static void assertRefused(MvcTestResult result) {
        assertThat(result).hasStatus(403).bodyText().doesNotContain("consent-marker", "application/pdf");
    }

    private static void assertDamaged(MvcTestResult result) {
        assertThat(result).hasStatus(500).bodyText()
                .contains("Clinical record could not be processed")
                .doesNotContain("-marker", "%PDF");
    }

    private static void assertUnavailable(MvcTestResult result) {
        assertThat(result).hasStatus(503).bodyText().doesNotContain("-marker", "%PDF", "application/pdf");
    }

    private Entry byDoctor(String action, String outcome, UUID target, String code) {
        return new Entry(doctor, "DOCTOR", action, outcome, patient, target, code, 1);
    }

    private Entry byPatient(String action, String outcome, UUID target, String code) {
        return new Entry(patient, "PATIENT", action, outcome, patient, target, code, 1);
    }

    private static byte[] pdf(String marker) {
        return ("%PDF-1.7\n" + marker + "\n%%EOF\n").getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] concat(byte[] start, String rest) {
        byte[] more = rest.getBytes(StandardCharsets.UTF_8);
        byte[] all = Arrays.copyOf(start, start.length + more.length);
        System.arraycopy(more, 0, all, start.length, more.length);
        return all;
    }

    private static String uploadPath(UUID ofPatient, UUID booked) {
        return "/api/attachments?patientId=" + ofPatient + "&appointmentId=" + booked;
    }

    private String breakGlassFile(UUID id) {
        return "/api/admin/patients/" + patient + "/break-glass/attachments/" + id;
    }

    private static String reason() {
        return "{\"reason\":\"synthetic emergency\"}";
    }

    private MvcTestResult upload(byte[] file) {
        return upload(doctor, patient, appointment, UUID.randomUUID(), file);
    }

    private MvcTestResult upload(UUID byDoctor, UUID ofPatient, UUID booked, UUID key, byte[] file) {
        return mvc.post().uri(uploadPath(ofPatient, booked))
                .header(HttpHeaders.AUTHORIZATION, bearer(byDoctor, "DOCTOR"))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .content(file)
                .exchange();
    }

    private byte[] download(UUID subject, String role, String path) {
        MvcTestResult result = get(subject, role, path);
        assertThat(result).hasStatusOk();
        return result.getResponse().getContentAsByteArray();
    }

    private byte[] object(UUID id) {
        return store.get(id.toString(), 2 * MAX).orElseThrow();
    }

    private static String filesOfTheStoreContaining(String text) {
        return TestObjectStore.inStore("grep -rla '" + text + "' /data || true");
    }

    private long count() {
        return sql.sql("select count(*) from attachments").query(Long.class).single();
    }

    private Path temporaryHead() {
        return headFile().resolveSibling("head.tmp");
    }
}
