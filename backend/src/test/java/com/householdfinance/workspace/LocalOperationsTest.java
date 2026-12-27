package com.householdfinance.workspace;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.access.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class LocalOperationsTest {
    @TempDir Path temp;
    final String password="synthetic backup passphrase";
    final AccessContext.Actor owner=new AccessContext.Actor("owner","owner",Set.of("ADMIN","EDITOR","READER"),0,true);
    final ObjectMapper json=new ObjectMapper();
    boolean authorized=true, protectionAvailable=true, publicationFails;
    int publications, verifications;
    byte[] content={1,2,3};
    final WorkspaceBackupService backups=new WorkspaceBackupService(null,json) {
        @Override public void exportScheduled(String pass,Consumer<byte[]> publish) {
            assertEquals(password,pass);publications++;
            if(publicationFails)throw new IllegalStateException("Synthetic failure");
            publish.accept(content);
        }
        @Override public Map<String,Long> verifyCurrent(byte[] bytes,String pass) {
            assertEquals(password,pass);verifications++;return Map.of();
        }
    };
    final AccessService users=new AccessService(null,"",null) {
        @Override public AccessContext.Actor active(String id,long revision) {
            return authorized&&id.equals("owner")&&revision==0?owner:null;
        }
    };
    final LocalSecretProtector secrets=new LocalSecretProtector() {
        @Override public String protect(String value) {
            if(!protectionAvailable)throw new IllegalStateException("Unavailable");
            assertEquals(password,value);return "sealed";
        }
        @Override public String unprotect(String value) {assertEquals("sealed",value);return password;}
    };
    private LocalOperations open(Instant instant) {
        var ops=new LocalOperations(backups,users,secrets,json,temp.resolve("operations"),
                Clock.fixed(instant,ZoneOffset.UTC),ZoneOffset.UTC,"UNKNOWN");
        try {
            ops.directory();
            ops.write("probe",new byte[]{1});
            Files.delete(temp.resolve("operations/probe"));
        } catch(Exception e) {throw new AssertionError("Synthetic operations storage probe failed",e);}
        ops.started();return ops;
    }
    @BeforeEach void setup() throws Exception {
        temp=temp.toRealPath();
        Path directory=temp.resolve("operations");
        if(directory.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.createDirectory(directory,java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                    java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
        } else {
            Files.createDirectory(directory);
            Path repo=Path.of("").toAbsolutePath();
            while(repo!=null&&!Files.exists(repo.resolve("windows/Common.ps1")))repo=repo.getParent();
            if(repo==null)throw new IllegalStateException("Repository root not found");
            var ps=new ProcessBuilder("powershell.exe","-NoProfile","-NonInteractive","-ExecutionPolicy","Bypass",
                    "-Command","$ErrorActionPreference='Stop'; . (Join-Path $env:GBD_TEST_REPO 'windows/Common.ps1'); Set-PrivatePath $env:GBD_TEST_DIRECTORY $true");
            ps.environment().put("GBD_TEST_REPO",repo.toString());
            ps.environment().put("GBD_TEST_DIRECTORY",directory.toString());
            ps.redirectErrorStream(true);
            var process=ps.start();
            String output=new String(process.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
            if(process.waitFor()!=0)throw new IllegalStateException("Synthetic ACL setup failed: "+output);
        }
        AccessContext.enter(owner);
    }
    @AfterEach void clear(){AccessContext.clear();}
    @Test void optInCatchUpVerifyAndDisableAcrossRestart() throws Exception {
        var start=Instant.parse("2026-01-01T10:00:00Z");
        var first=open(start);
        assertFalse(first.status().enabled());
        first.configure(password,30,"02:00");
        assertFalse(Files.readString(temp.resolve("operations/operations.json")).contains(password));
        first.stopped();
        var later=open(start.plus(Duration.ofDays(1)));
        later.tick();
        assertEquals("VERIFIED",later.status().result());
        assertEquals(1,later.status().files().size());
        String name=later.status().files().getFirst().name();
        assertArrayEquals(new byte[]{1,2,3},later.download(name));
        later.verify(name,password);
        assertEquals(2,verifications);
        later.disable();
        assertFalse(later.status().enabled());
        assertFalse(Files.readString(temp.resolve("operations/operations.json")).contains("sealed"));
        assertThrows(IllegalArgumentException.class,later::runNow);
        later.stopped();
    }
    @Test void failedBackupAndChangedFilesNeverPruneOldCopies() throws Exception {
        var start=Instant.parse("2026-01-01T10:00:00Z");
        var first=open(start);first.configure(password,1,"02:00");first.runNow();
        String name=first.status().files().getFirst().name();
        Path old=temp.resolve("operations").resolve(name);
        Files.write(old,new byte[]{9});
        first.stopped();
        var later=open(start.plus(Duration.ofDays(3)));
        publicationFails=true;
        assertThrows(IllegalStateException.class,later::runNow);
        assertTrue(Files.exists(old));
        publicationFails=false;content=new byte[]{4,5};
        later.runNow();
        assertTrue(Files.exists(old));
        assertThrows(IllegalArgumentException.class,()->later.download(name));
        later.stopped();
    }
    @Test void expiredVerifiedCopiesArePrunedButManualFilesRemain() throws Exception {
        var start=Instant.parse("2026-01-01T10:00:00Z");
        var first=open(start);first.configure(password,1,"02:00");first.runNow();
        String name=first.status().files().getFirst().name();
        Path dir=temp.resolve("operations"), manual=dir.resolve("manual.hfb");
        Files.write(manual,new byte[]{8});first.stopped();
        var later=open(start.plus(Duration.ofDays(3)));later.runNow();
        assertFalse(Files.exists(dir.resolve(name)));
        assertArrayEquals(new byte[]{8},Files.readAllBytes(manual));
        assertEquals(1,later.status().files().size());later.stopped();
    }
    @Test void concurrentReplacementDuringPruningIsPreserved() throws Exception {
        var start=Instant.parse("2026-01-01T10:00:00Z");
        var first=open(start);first.configure(password,1,"02:00");first.runNow();first.stopped();
        var later=new LocalOperations(backups,users,secrets,json,temp.resolve("operations"),
                Clock.fixed(start.plus(Duration.ofDays(3)),ZoneOffset.UTC),ZoneOffset.UTC,"UNKNOWN") {
            @Override void moveToQuarantine(Path source,Path quarantine) throws java.io.IOException {
                Path replacement=source.resolveSibling("replacement");
                Files.write(replacement,new byte[]{9,9});
                Files.move(replacement,source,StandardCopyOption.REPLACE_EXISTING);
                super.moveToQuarantine(source,quarantine);
            }
        };
        later.started();later.runNow();
        try(var files=Files.list(temp.resolve("operations"))) {
            var quarantine=files.filter(p->p.getFileName().toString().startsWith("quarantine-")).findFirst().orElseThrow();
            assertArrayEquals(new byte[]{9,9},Files.readAllBytes(quarantine));
        }
        later.stopped();
    }
    @Test void boundedRegistryCanForgetWithoutDeletingFiles() throws Exception {
        var ops=open(Instant.parse("2026-01-01T10:00:00Z"));ops.configure(password,30,"02:00");ops.runNow();
        String name=ops.status().files().getFirst().name();
        Path file=temp.resolve("operations").resolve(name);
        ops.forget(name);
        assertTrue(Files.exists(file));assertTrue(ops.status().files().isEmpty());
        ops.stopped();
        var stored=json.readValue(temp.resolve("operations/operations.json").toFile(),LocalOperations.State.class);
        stored.files=new ArrayList<>(Collections.nCopies(1001,new LocalOperations.ArchiveFile(
            "scheduled-00000000-0000-0000-0000-000000000000.hfb","2026-01-01T10:00:00Z","a")));
        json.writeValue(temp.resolve("operations/operations.json").toFile(),stored);
        var full=open(Instant.parse("2026-01-01T10:00:00Z"));
        assertThrows(IllegalArgumentException.class,full::runNow);
        full.forget(stored.files.getFirst().name());
        assertEquals(1000,full.status().files().size());
        full.disable();full.stopped();
        var restarted=open(Instant.parse("2026-01-02T10:00:00Z"));
        assertFalse(restarted.status().enabled());assertEquals(1000,restarted.status().files().size());
        restarted.stopped();
    }
    @Test void revokedOwnerAndUnavailableProtectionFailClosed() {
        var ops=open(Instant.parse("2026-01-01T10:00:00Z"));
        ops.configure(password,30,"02:00");
        authorized=false;
        assertThrows(IllegalArgumentException.class,ops::runNow);
        assertFalse(ops.status().enabled());
        assertEquals(0,publications);
        protectionAvailable=false;
        assertThrows(IllegalStateException.class,()->ops.configure(password,30,"02:00"));
        assertFalse(ops.status().enabled());
        ops.stopped();
    }
    @Test void nonCustodianCannotInspectOrChangeOperations() {
        var ops=open(Instant.now());
        AccessContext.enter(new AccessContext.Actor("member","member",Set.of("ADMIN"),0,false));
        assertThrows(org.springframework.web.server.ResponseStatusException.class,ops::status);
        assertThrows(org.springframework.web.server.ResponseStatusException.class,ops::disable);
        ops.stopped();
    }
}
