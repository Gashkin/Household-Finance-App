package com.householdfinance.workspace;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/** Windows user-scoped DPAPI. No secret is placed in command arguments or logs. */
@Component
public class LocalSecretProtector {
    public String protect(String value) { return transform(value, true); }
    public String unprotect(String value) { return transform(value, false); }
    private String transform(String value, boolean protect) {
        if (!System.getProperty("os.name").startsWith("Windows"))
            throw new IllegalStateException("Windows secret protection is unavailable");
        String operation=protect?"Protect":"Unprotect";
        String script="$ErrorActionPreference='Stop'; Add-Type -AssemblyName System.Security; "
            +"$b=[Convert]::FromBase64String([Console]::ReadLine()); "
            +"$r=[Security.Cryptography.ProtectedData]::"+operation+"($b,$null,[Security.Cryptography.DataProtectionScope]::CurrentUser); "
            +"[Console]::WriteLine([Convert]::ToBase64String($r)); [Array]::Clear($b,0,$b.Length); [Array]::Clear($r,0,$r.Length)";
        String encoded=Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
        String root=System.getenv("SystemRoot");
        if(root==null) throw new IllegalStateException("Windows secret protection is unavailable");
        try {
            Process p=new ProcessBuilder(Path.of(root,"System32","WindowsPowerShell","v1.0","powershell.exe").toString(),
                    "-NoProfile","-NonInteractive","-EncodedCommand",encoded)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            String input=protect?Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)):value;
            try(var out=p.getOutputStream()) { out.write((input+"\n").getBytes(StandardCharsets.US_ASCII)); }
            if(!p.waitFor(15,TimeUnit.SECONDS)) { p.destroyForcibly(); throw new IllegalStateException(); }
            String result=new String(p.getInputStream().readNBytes(8192),StandardCharsets.US_ASCII).strip();
            if(p.exitValue()!=0 || result.isEmpty()) throw new IllegalStateException();
            return protect?result:new String(Base64.getDecoder().decode(result),StandardCharsets.UTF_8);
        } catch(Exception e) {
            if(e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException("Windows secret protection is unavailable");
        }
    }
}
