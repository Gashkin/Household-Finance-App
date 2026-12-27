package com.householdfinance.workspace;

import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.security.cert.X509Certificate;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

interface HomeTransport {
    boolean accepts(HttpServletRequest request);
    String origin();
}

/** Direct, explicitly configured home TLS listener. Forwarded metadata is never trusted. */
@Component
public final class HomeDeviceAccess implements HomeTransport {
    private final boolean enabled;
    private final String address;
    private final int port;
    private final int network;
    private final int mask;
    private final X509Certificate certificate;
    private final java.security.cert.Certificate[] chain;
    private final KeyStore keys;
    private final char[] password;

    public HomeDeviceAccess(@Value("${workspace.home.enabled:false}") boolean enabled,
            @Value("${workspace.home.address:}") String address,
            @Value("${workspace.home.subnet:}") String subnet,
            @Value("${workspace.home.port:8443}") int port,
            @Value("${workspace.home.keystore:}") String keystore,
            @Value("${workspace.home.password:}") String password) {
        this.enabled=enabled; this.address=address; this.port=port;
        if(!enabled) { network=0; mask=0; certificate=null; chain=null; keys=null; this.password=new char[0]; return; }
        try {
            int ip=ipv4(address);
            String[] parts=subnet.split("/",-1);
            if(parts.length!=2) throw new IllegalArgumentException();
            int prefix=Integer.parseInt(parts[1]);
            if(prefix<8 || prefix>30 || !privateIp(ip) || port<1024 || port>65535 || password.length()<24)
                throw new IllegalArgumentException();
            mask=-1 << (32-prefix); network=ipv4(parts[0]);
            if((ip & mask)!=network || (network & mask)!=network || !privateIp(network)
                    || !privateIp(network | ~mask) || ip==network || ip==(network | ~mask))
                throw new IllegalArgumentException();
            InetAddress local=InetAddress.getByAddress(new byte[]{(byte)(ip>>>24),(byte)(ip>>>16),(byte)(ip>>>8),(byte)ip});
            NetworkInterface nic=NetworkInterface.getByInetAddress(local);
            if(nic==null || !nic.isUp() || nic.isLoopback() || nic.getInterfaceAddresses().stream()
                    .noneMatch(a->a.getAddress().equals(local) && a.getNetworkPrefixLength()==prefix))
                throw new IllegalArgumentException();
            this.password=password.toCharArray();
            keys=KeyStore.getInstance("PKCS12");
            try(InputStream in=Files.newInputStream(Path.of(keystore))) { keys.load(in,this.password); }
            if(!keys.isKeyEntry("server") || !(keys.getKey("server",this.password) instanceof PrivateKey))
                throw new IllegalArgumentException();
            certificate=(X509Certificate)keys.getCertificate("server");
            validateCertificate(certificate,address);
            chain=keys.getCertificateChain("server");
            if(chain==null || chain.length<2) throw new IllegalArgumentException();
            for(var cert:chain) ((X509Certificate)cert).checkValidity();
        } catch(Exception e) {
            throw new IllegalStateException("Home HTTPS configuration is invalid. Check the private interface, subnet and certificate using the local recovery guide.",e);
        }
    }
    static int ipv4(String s) {
        String[] parts=s.split("\\.",-1);
        if(parts.length!=4) throw new IllegalArgumentException();
        int n=0;
        for(String p:parts) {
            if(!p.matches("0|[1-9][0-9]{0,2}")) throw new IllegalArgumentException();
            int v=Integer.parseInt(p);
            if(v>255) throw new IllegalArgumentException();
            n=(n<<8)|v;
        }
        return n;
    }
    static boolean privateIp(int n) {
        return (n & 0xff000000)==0x0a000000 || (n & 0xfff00000)==0xac100000 || (n & 0xffff0000)==0xc0a80000;
    }
    static void validateCertificate(X509Certificate cert,String ip) throws Exception {
        cert.checkValidity();
        var names=cert.getSubjectAlternativeNames();
        if(names==null || names.stream().noneMatch(n->Integer.valueOf(7).equals(n.get(0)) && ip.equals(n.get(1))))
            throw new IllegalArgumentException("Certificate requires the configured IP address as a subject alternative name");
        var usage=cert.getExtendedKeyUsage();
        if(usage!=null && !usage.contains("1.3.6.1.5.5.7.3.1")) throw new IllegalArgumentException("Server authentication required");
    }
    public boolean enabled(){return enabled;}
    public String address(){return address;}
    public int port(){return port;}
    public String origin(){return "https://"+address+":"+port;}
    KeyStore keys(){return keys;}
    char[] password(){return password.clone();}
    static boolean peerAllowed(String address,int network,int mask) {
        try {
            int peer=ipv4(address);
            return privateIp(peer) && (peer & mask)==network && peer!=network && peer!=(network | ~mask);
        } catch(IllegalArgumentException e){return false;}
    }
    static boolean hasForwardedHeaders(HttpServletRequest request) {
        var names=request.getHeaderNames();
        if(names==null) return true;
        while(names.hasMoreElements()) {
            String name=names.nextElement().toLowerCase(Locale.ROOT);
            if(name.equals("forwarded") || name.startsWith("x-forwarded-") || name.equals("x-real-ip")) return true;
        }
        return false;
    }
    public boolean accepts(HttpServletRequest r) {
        if(!enabled || !r.isSecure() || r.getLocalPort()!=port || !address.equals(r.getLocalAddr())
                || !(address+":"+port).equals(r.getHeader("Host"))) return false;
        if(hasForwardedHeaders(r)) return false;
        try {
            if(!peerAllowed(r.getRemoteAddr(),network,mask)) return false;
            validateCertificate(certificate,address);
            for(var cert:chain) ((X509Certificate)cert).checkValidity();
            return r.getHeader("Origin")==null || origin().equals(r.getHeader("Origin"));
        } catch(Exception e){return false;}
    }
}
