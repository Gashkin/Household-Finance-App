package com.householdfinance.workspace;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController @RequestMapping("/api/workspace/operations")
public class OperationsController {
    private final LocalOperations operations;
    private final WorkspaceBackupService backups;
    private final ObjectMapper json;
    public OperationsController(LocalOperations operations,WorkspaceBackupService backups,ObjectMapper json) {
        this.operations=operations;this.backups=backups;this.json=json;
    }
    record Request(String password,int retentionDays,String time,String name,String backup) {}
    private Request read(HttpServletRequest request,int max) throws IOException {
        byte[] bytes=request.getInputStream().readNBytes(max+1);
        try {
            if(bytes.length>max)throw new IllegalArgumentException("Request too large");
            Request input=json.readValue(bytes,Request.class);
            if(input==null)throw new IllegalArgumentException("Missing request");
            return input;
        } catch(IOException e){throw new IllegalArgumentException("Invalid request");}
        finally {Arrays.fill(bytes,(byte)0);}
    }
    @GetMapping("/status") public LocalOperations.Status status(){return operations.status();}
    @PostMapping("/configure") public LocalOperations.Status configure(HttpServletRequest request) throws IOException {
        var input=read(request,4096);operations.configure(input.password(),input.retentionDays(),input.time());return operations.status();
    }
    @PostMapping("/disable") public LocalOperations.Status disable(){operations.disable();return operations.status();}
    @PostMapping("/run") public LocalOperations.Status run(){operations.runNow();return operations.status();}
    @PostMapping("/forget") public LocalOperations.Status forget(HttpServletRequest request) throws IOException {
        operations.forget(read(request,4096).name());return operations.status();
    }
    @PostMapping("/download") public ResponseEntity<byte[]> download(HttpServletRequest request) throws IOException {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM).header("Content-Disposition","attachment; filename=scheduled-backup.hfb")
            .body(operations.download(read(request,4096).name()));
    }
    @PostMapping("/verify") public Map<String,Object> verify(HttpServletRequest request) throws IOException {
        var input=read(request,14*1024*1024);
        if(input.name()!=null)operations.verify(input.name(),input.password());
        else {
            byte[] bytes;
            try {bytes=Base64.getDecoder().decode(Objects.requireNonNull(input.backup()));}
            catch(RuntimeException e){throw new IllegalArgumentException("Invalid backup");}
            backups.verifyCurrent(bytes,input.password());
        }
        return Map.of("verified",true,"scope","Authenticated archive and manifest. Full validation occurs on restore.");
    }
    @PostMapping("/support") public ResponseEntity<Map<String,Object>> support() {
        return ResponseEntity.ok().header("Content-Disposition","attachment; filename=household-support.json").body(operations.support());
    }
    @ExceptionHandler({IllegalArgumentException.class,IllegalStateException.class})
    public ResponseEntity<Map<String,String>> invalid(RuntimeException e) {
        return ResponseEntity.badRequest().body(Map.of("error",Objects.toString(e.getMessage(),"Operation failed")));
    }
}
