package com.householdfinance.workspace;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.access.AccessContext;
import com.householdfinance.access.AccessService;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.*;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import jakarta.annotation.PreDestroy;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Local, explicitly delegated backup scheduling. State lives outside the financial database. */
@Service
public class LocalOperations {
    public static class State {
        public boolean enabled;
        public String protectedPassword;
        public long ownerRevision;
        public int retentionDays=30;
        public String time="02:00", lastAttempt, lastVerified, nextDue, result="NOT_CONFIGURED";
        public List<ArchiveFile> files=new ArrayList<>();
    }
    public record ArchiveFile(String name, String created, String sha256) {}
    public record Event(String code, String at, String correlation) {}
    public record Status(boolean available, boolean enabled, int retentionDays, String time,
                         String lastAttempt, String lastVerified, String nextDue, String result, String zone,
                         List<ArchiveFile> files, String startup, String version) {}
    private final WorkspaceBackupService backups;
    private final AccessService users;
    private final LocalSecretProtector secrets;
    private final ObjectMapper json;
    private final Path root;
    private final Clock clock;
    private final ZoneId zone;
    private final String version;
    private final Deque<Event> events=new ArrayDeque<>();
    private State state=new State();
    private String startup="STARTING";
    private boolean ready;

    @org.springframework.beans.factory.annotation.Autowired
    public LocalOperations(WorkspaceBackupService backups, AccessService users, LocalSecretProtector secrets,
            ObjectMapper json, @Value("${workspace.operations-dir:}") String directory,
            @Value("${workspace.time-zone:Europe/Dublin}") String zone,
            @Value("${workspace.release:UNKNOWN}") String version) {
        this(backups,users,secrets,json,directory.isBlank()?null:Path.of(directory).toAbsolutePath().normalize(),
             Clock.systemUTC(),ZoneId.of(zone),version);
    }
    LocalOperations(WorkspaceBackupService backups, AccessService users, LocalSecretProtector secrets,
            ObjectMapper json, Path root, Clock clock, ZoneId zone, String version) {
        this.backups=backups;this.users=users;this.secrets=secrets;this.json=json;
        this.root=root;this.clock=clock;this.zone=zone;
        this.version=version!=null&&version.matches("[0-9a-f]{40}")?version:"UNKNOWN";
    }
    private Instant now(){return clock.instant();}
    private static final Set<String> EVENT_CODES=Set.of("STARTED","STOPPED","PREVIOUS_UNCLEAN_SHUTDOWN",
            "STORAGE_UNAVAILABLE","PREVIOUS_STARTUP_FAILED","BACKUP_CONFIGURED","BACKUP_DISABLED","BACKUP_VERIFIED","BACKUP_FAILED",
            "BACKUP_AUTHORIZATION_REVOKED","RETENTION_SKIPPED","BACKUP_FORGOTTEN");
    private void event(String code) {
        events.addLast(new Event(code,now().toString(),UUID.randomUUID().toString()));
        while(events.size()>200)events.removeFirst();
        if(ready)try{write("operations-audit.json",json.writeValueAsBytes(events));}catch(Exception ignored){}
    }
    private void safePath(Path p) throws IOException {
        for(Path x=p.toAbsolutePath().normalize();x!=null;x=x.getParent()) {
            if(Files.exists(x,NOFOLLOW_LINKS)) {
                var a=Files.readAttributes(x,BasicFileAttributes.class,NOFOLLOW_LINKS);
                if(a.isSymbolicLink()||a.isOther()||!x.toRealPath().equals(x))
                    throw new IOException("Links are not supported ("+(x.getParent()==null?"root":"ancestor")
                            +", symbolic="+a.isSymbolicLink()+", other="+a.isOther()
                            +", canonical="+x.toRealPath().equals(x)+")");
            }
        }
    }
    // Windows may assign the Administrators group as the default owner for newly
    // created files in elevated processes. Keep new objects owned by the private
    // parent owner before validating their inherited access rules.
    private void inheritOwner(Path path,Path parent) throws IOException {
        if(Files.getFileAttributeView(path,AclFileAttributeView.class,NOFOLLOW_LINKS)!=null) {
            var owner=Files.getOwner(parent,NOFOLLOW_LINKS);
            if(!Files.getOwner(path,NOFOLLOW_LINKS).equals(owner))Files.setOwner(path,owner);
        }
    }
    private void privateAcl(Path path) throws IOException {
        var view=Files.getFileAttributeView(path,AclFileAttributeView.class,NOFOLLOW_LINKS);
        if(view!=null) {
            var owner=Files.getOwner(root,NOFOLLOW_LINKS);
            if(!Files.getOwner(path,NOFOLLOW_LINKS).equals(owner))
                throw new IOException("Operations file owner differs from directory owner");
            if(view.getAcl().stream().anyMatch(a->a.type()==AclEntryType.ALLOW && !a.principal().equals(owner)))
                throw new IOException("Operations file ACL allows another principal");
        }
    }
    void directory() throws IOException {
        if(root==null)throw new IOException("Local operations directory is not configured");
        safePath(root);
        if(!Files.exists(root,NOFOLLOW_LINKS)) {
            if(root.getFileSystem().supportedFileAttributeViews().contains("posix"))
                Files.createDirectory(root,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            else {
                Files.createDirectory(root);
                inheritOwner(root,root.getParent());
            }
        }
        safePath(root);
        if(!Files.isDirectory(root,NOFOLLOW_LINKS))throw new IOException("Invalid directory");
        privateAcl(root);
        if(root.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            if(!Files.getPosixFilePermissions(root,NOFOLLOW_LINKS).equals(PosixFilePermissions.fromString("rwx------")))
                throw new IOException("Operations directory must be private");
        }
    }
    private Path file(String name) throws IOException {
        directory();
        if(!name.matches("[a-zA-Z0-9.-]+")||name.contains(".."))throw new IOException("Invalid file");
        Path p=root.resolve(name);safePath(p);return p;
    }
    private byte[] read(Path p,int limit) throws IOException {
        if(!Files.isRegularFile(p,NOFOLLOW_LINKS)||Files.size(p)>limit)throw new IOException("Invalid file");
        privateAcl(p);
        try(var in=Files.newInputStream(p,NOFOLLOW_LINKS)) {
            byte[] b=in.readNBytes(limit+1);if(b.length>limit)throw new IOException("File too large");return b;
        }
    }
    void write(String name,byte[] bytes) throws IOException {
        Path dest=file(name), temp=file("tmp-"+UUID.randomUUID());
        try {
            Files.write(temp,bytes,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,NOFOLLOW_LINKS);
            if(temp.getFileSystem().supportedFileAttributeViews().contains("posix"))
                Files.setPosixFilePermissions(temp,PosixFilePermissions.fromString("rw-------"));
            inheritOwner(temp,root);
            privateAcl(temp);
            Files.move(temp,dest,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } finally {Files.deleteIfExists(temp);}
    }
    private static final int MAX_REGISTERED=1001, MAX_STATE_BYTES=256*1024;
    private void save() throws IOException {
        byte[] bytes=json.writeValueAsBytes(state);
        if(state.files.size()>MAX_REGISTERED || bytes.length>MAX_STATE_BYTES)
            throw new IOException("Backup registry is full");
        write("operations.json",bytes);
    }
    @EventListener(ApplicationReadyEvent.class)
    public synchronized void started() {
        startup="HEALTHY";ready=true;
        if(root!=null)try {
            Path config=file("operations.json");
            if(Files.exists(config,NOFOLLOW_LINKS)) {
                state=json.readValue(read(config,MAX_STATE_BYTES),State.class);
                if(state==null || state.files==null || state.files.size()>MAX_REGISTERED)
                    throw new IOException("Invalid backup registry");
            }
            Path audit=file("operations-audit.json");
            if(Files.exists(audit,NOFOLLOW_LINKS)) {
                Event[] prior=json.readValue(read(audit,128*1024),Event[].class);
                for(Event e:prior)if(e!=null && EVENT_CODES.contains(e.code())
                        && e.correlation()!=null && e.correlation().matches("[0-9a-f-]{36}")) {
                    try{Instant.parse(e.at());events.addLast(e);}catch(RuntimeException ignored){}
                }
                while(events.size()>200)events.removeFirst();
            }
            if("true".equals(System.getenv("WORKSPACE_PREVIOUS_START_FAILED")))event("PREVIOUS_STARTUP_FAILED");
            Path launch=root.getParent().resolve("launch-pending");
            safePath(launch);
            Files.deleteIfExists(launch);
            Path marker=file("running");
            if(Files.exists(marker,NOFOLLOW_LINKS))event("PREVIOUS_UNCLEAN_SHUTDOWN");
            write("running",new byte[]{1});
        } catch(Exception e){startup="OPERATIONS_STORAGE_UNAVAILABLE";ready=false;event("STORAGE_UNAVAILABLE");}
        event("STARTED");
    }
    @PreDestroy public synchronized void stopped() {
        event("STOPPED");
        if(root!=null&&ready)try{Files.deleteIfExists(file("running"));}catch(Exception ignored){}
    }
    private void custodian(){AccessContext.requireCustodian();}
    public synchronized Status status() {
        custodian();
        return new Status(ready,state.enabled,state.retentionDays,state.time,state.lastAttempt,state.lastVerified,
                state.nextDue,state.result,zone.getId(),List.copyOf(state.files),startup,version);
    }
    private String next(String time,Instant after) {
        LocalTime t=LocalTime.parse(time);
        ZonedDateTime due=after.atZone(zone).toLocalDate().atTime(t).atZone(zone);
        if(!due.toInstant().isAfter(after))due=due.toLocalDate().plusDays(1).atTime(t).atZone(zone);
        return due.toInstant().toString();
    }
    public synchronized void configure(String password,int retention,String time) {
        custodian();
        if(!ready)throw new IllegalArgumentException("Local operations storage unavailable");
        BackupCrypto.validatePassword(password);
        if(retention<1||retention>365||time==null||!time.matches("([01]\\d|2[0-3]):[0-5]\\d"))
            throw new IllegalArgumentException("Choose a daily time and retention of 1–365 days");
        String protectedValue=secrets.protect(password);
        if(!password.equals(secrets.unprotect(protectedValue)))throw new IllegalStateException("Secret protection failed");
        State old=state;
        State s=new State();s.files=new ArrayList<>(old.files);s.lastAttempt=old.lastAttempt;s.lastVerified=old.lastVerified;
        s.enabled=true;s.protectedPassword=protectedValue;s.ownerRevision=AccessContext.actor().revision();
        s.retentionDays=retention;s.time=time;s.nextDue=next(time,now());s.result="CONFIGURED";state=s;
        try{save();}catch(IOException e){state=old;throw new IllegalStateException("Cannot save backup settings");}
        event("BACKUP_CONFIGURED");
    }
    public synchronized void disable() {
        custodian();if(!ready)throw new IllegalArgumentException("Local operations storage unavailable");
        boolean enabled=state.enabled;String secret=state.protectedPassword, due=state.nextDue;
        state.enabled=false;state.protectedPassword=null;state.nextDue=null;state.result="DISABLED";
        try{save();}catch(IOException e){state.enabled=enabled;state.protectedPassword=secret;state.nextDue=due;throw new IllegalStateException("Cannot save backup settings");}
        event("BACKUP_DISABLED");
    }
    private static String digest(byte[] bytes) {
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
        catch(GeneralSecurityException e){throw new IllegalStateException();}
    }
    private byte[] owned(ArchiveFile entry) throws IOException {
        if(!entry.name().matches("scheduled-[0-9a-f-]{36}\\.hfb"))throw new IOException("Invalid registry");
        byte[] b=read(file(entry.name()),BackupCrypto.MAX_BYTES);
        if(!digest(b).equals(entry.sha256()))throw new IOException("Backup changed");
        return b;
    }
    public synchronized byte[] download(String name) {
        custodian();
        var entry=state.files.stream().filter(f->f.name().equals(name)).findFirst()
            .orElseThrow(()->new IllegalArgumentException("Unknown backup"));
        try{return owned(entry);}catch(IOException e){throw new IllegalArgumentException("Backup is missing or changed");}
    }
    /** Remove only the registry entry. The encrypted file is deliberately left untouched. */
    public synchronized void forget(String name) {
        custodian();
        var entry=state.files.stream().filter(f->f.name().equals(name)).findFirst()
            .orElseThrow(()->new IllegalArgumentException("Unknown backup"));
        int index=state.files.indexOf(entry);
        state.files.remove(index);
        String oldResult=state.result,oldDue=state.nextDue;
        if("REGISTRY_FULL".equals(state.result)) {
            state.result="CONFIGURED";if(state.enabled)state.nextDue=now().toString();
        }
        try{save();}catch(IOException e){state.files.add(index,entry);state.result=oldResult;state.nextDue=oldDue;throw new IllegalStateException("Cannot save backup settings");}
        event("BACKUP_FORGOTTEN");
    }
    void moveToQuarantine(Path source,Path quarantine) throws IOException {
        Files.move(source,quarantine,StandardCopyOption.ATOMIC_MOVE);
    }
    /** Move to a unique private name before checking content. Never delete the original pathname. */
    private void prune(ArchiveFile entry) throws IOException {
        if(!entry.name().matches("scheduled-[0-9a-f-]{36}\\.hfb"))throw new IOException("Invalid registry");
        Path source=file(entry.name());
        if(!Files.exists(source,NOFOLLOW_LINKS))return;
        // Avoid moving a file already known to have changed.
        owned(entry);
        Path quarantine=file("quarantine-"+UUID.randomUUID());
        moveToQuarantine(source,quarantine);
        byte[] bytes=read(quarantine,BackupCrypto.MAX_BYTES);
        // If a concurrent replacement was moved, preserve it under the private quarantine name.
        // Never restore over the original path and never delete unverified content.
        if(!digest(bytes).equals(entry.sha256()))throw new IOException("Backup changed");
        Files.delete(quarantine);
    }
    public synchronized void verify(String name,String password) {
        custodian();backups.verifyCurrent(download(name),password);event("BACKUP_VERIFIED");
    }
    public synchronized void runNow() {
        custodian();run();
    }
    @Scheduled(initialDelay=15000,fixedDelay=60000)
    public synchronized void tick() {
        if(ready&&state.enabled&&state.nextDue!=null) {
            try {if(!now().isBefore(Instant.parse(state.nextDue)))run();}
            catch(RuntimeException e){event("BACKUP_FAILED");}
        }
    }
    private void run() {
        if(!ready||!state.enabled)throw new IllegalArgumentException("Scheduled backups are disabled");
        if(state.files.size()>=MAX_REGISTERED) {
            state.result="REGISTRY_FULL";state.nextDue=null;
            try{save();}catch(IOException ignored){}
            throw new IllegalArgumentException("Backup registry is full. Forget an old entry to continue.");
        }
        var actor=users.active("owner",state.ownerRevision);
        if(actor==null||!actor.custodian()) {
            state.enabled=false;state.protectedPassword=null;state.nextDue=null;state.result="AUTHORIZATION_REVOKED";
            try{save();}catch(IOException ignored){}
            event("BACKUP_AUTHORIZATION_REVOKED");throw new IllegalArgumentException("Backup authorization changed. Configure again.");
        }
        var previous=AccessContext.actor();AccessContext.enter(actor);
        state.lastAttempt=now().toString();state.nextDue=next(state.time,now());
        try {
            String password=secrets.unprotect(state.protectedPassword);
            String name="scheduled-"+UUID.randomUUID()+".hfb";
            String[] hash=new String[1];
            backups.exportScheduled(password,bytes->{
                try {
                    write(name,bytes);
                    // Verify the actual published bytes before committing the source receipt.
                    byte[] stored=read(file(name),BackupCrypto.MAX_BYTES);
                    if(!digest(stored).equals(digest(bytes)))throw new IOException("Backup changed");
                    backups.verifyCurrent(stored,password);
                    hash[0]=digest(stored);
                } catch(IOException e) {throw new java.io.UncheckedIOException(e);}
            });
            state.files.add(new ArchiveFile(name,now().toString(),hash[0]));
            state.lastVerified=now().toString();state.result="VERIFIED";
            save();event("BACKUP_VERIFIED");
            Instant cutoff=now().minus(Duration.ofDays(state.retentionDays));
            for(var entry:List.copyOf(state.files)) {
                if(entry.name().equals(name)||!Instant.parse(entry.created()).isBefore(cutoff))continue;
                try {
                    prune(entry);
                    state.files.remove(entry);
                }catch(Exception e){event("RETENTION_SKIPPED");}
            }
            save();
        }catch(Exception e) {
            state.result="BACKUP_FAILED";event("BACKUP_FAILED");
            try{save();}catch(IOException ignored){}
            throw new IllegalStateException("Backup failed. Previous backups were retained.");
        }finally{if(previous==null)AccessContext.clear();else AccessContext.enter(previous);}
    }
    public synchronized Map<String,Object> support() {
        custodian();
        return Map.of("version",version,"startup",startup,"events",List.copyOf(events),
                "backupState",Set.of("NOT_CONFIGURED","CONFIGURED","DISABLED","VERIFIED","BACKUP_FAILED","AUTHORIZATION_REVOKED","REGISTRY_FULL").contains(Objects.toString(state.result,""))?state.result:"UNKNOWN","generatedAt",now().toString());
    }
}
