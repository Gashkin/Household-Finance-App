package com.householdfinance.workspace;

import jakarta.servlet.http.Cookie;
import java.security.*;
import java.security.cert.X509Certificate;
import java.nio.file.*;
import java.net.*;
import java.net.http.*;
import java.time.*;
import java.util.*;
import javax.net.ssl.*;
import org.apache.catalina.startup.Tomcat;
import org.apache.catalina.connector.*;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.mock.web.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class HomeDeviceAccessTest {
    @TempDir Path temp;

    @Test void onlyCanonicalPrivateAddressesAndExplicitConfiguration() {
        assertTrue(HomeDeviceAccess.privateIp(HomeDeviceAccess.ipv4("192.168.1.25")));
        assertTrue(HomeDeviceAccess.privateIp(HomeDeviceAccess.ipv4("172.16.0.2")));
        assertFalse(HomeDeviceAccess.privateIp(HomeDeviceAccess.ipv4("172.32.0.2")));
        assertFalse(HomeDeviceAccess.privateIp(HomeDeviceAccess.ipv4("127.0.0.1")));
        for(String bad:List.of("localhost","192.168.01.2","1.2.3","1.2.3.256","0x7f.0.0.1"))
            assertThrows(IllegalArgumentException.class,()->HomeDeviceAccess.ipv4(bad));
        int network=HomeDeviceAccess.ipv4("192.168.1.0"), mask=0xffffff00;
        assertTrue(HomeDeviceAccess.peerAllowed("192.168.1.23",network,mask));
        for(String bad:List.of("192.168.2.23","127.0.0.1","192.168.1.0","192.168.1.255","8.8.8.8","::1"))
            assertFalse(HomeDeviceAccess.peerAllowed(bad,network,mask));
        var request=new MockHttpServletRequest();
        assertFalse(HomeDeviceAccess.hasForwardedHeaders(request));
        request.addHeader("X-Forwarded-Unrecognized","spoof");
        assertTrue(HomeDeviceAccess.hasForwardedHeaders(request));
        assertFalse(new HomeDeviceAccess(false,"","","8443".length(),"","").enabled());
        assertThrows(IllegalStateException.class,()->new HomeDeviceAccess(true,"127.0.0.1","127.0.0.0/8",8443,"missing","synthetic-password-long-enough"));
        assertThrows(IllegalStateException.class,()->new HomeDeviceAccess(true,"192.168.1.2","0.0.0.0/0",8443,"missing","synthetic-password-long-enough"));
    }

    @Test void sessionsCannotCrossTransportAndOnlyOwnerCanRevoke() {
        var lan=new MockHttpServletRequest();lan.setSecure(true);
        HomeTransport home=new HomeTransport(){
            public boolean accepts(jakarta.servlet.http.HttpServletRequest request){return request==lan;}
            public String origin(){return "https://192.168.1.2:8443";}
        };
        var filter=new WorkspaceFilter("synthetic-local-workspace-password","",null,home);
        var local=new MockHttpServletRequest();
        var response=new MockHttpServletResponse();
        assertEquals(204,filter.login("synthetic-local-workspace-password",lan,response));
        String header=response.getHeader("Set-Cookie");
        assertTrue(header.contains("Secure"));
        String token=header.split(";",2)[0].split("=",2)[1];
        lan.setCookies(new Cookie("workspace_session",token));local.setCookies(new Cookie("workspace_session",token));
        assertTrue(filter.authenticated(lan));assertFalse(filter.authenticated(local));
        var device=filter.devices(lan).get(0);
        assertFalse(filter.revokeDevice(local,device.id()));
        assertTrue(filter.revokeDevice(lan,device.id()));
        assertFalse(filter.authenticated(lan));
    }

    @Test void homeLeaseExpiresWithoutForegroundRenewal() {
        var clock=new WorkspaceFilterTest.MutableClock();
        var filter=new WorkspaceFilter("synthetic-local-workspace-password","",clock);
        org.springframework.test.util.ReflectionTestUtils.setField(filter,"home",new HomeTransport(){
            public boolean accepts(jakarta.servlet.http.HttpServletRequest r){return r.isSecure();}
            public String origin(){return "https://192.168.1.2:8443";}
        });
        var lan=new MockHttpServletRequest();lan.setSecure(true);
        var login=new MockHttpServletResponse();
        assertEquals(204,filter.login("synthetic-local-workspace-password",lan,login));
        lan.setCookies(new Cookie("workspace_session",login.getHeader("Set-Cookie").split(";",2)[0].split("=",2)[1]));
        clock.now=clock.now.plusSeconds(29);
        assertTrue(filter.renewHomeLease(lan));
        clock.now=clock.now.plusSeconds(29);
        assertTrue(filter.authenticated(lan)); // ordinary requests cannot extend the lease
        clock.now=clock.now.plusSeconds(1);
        assertFalse(filter.authenticated(lan));assertFalse(filter.renewHomeLease(lan));
    }

    @Test void recoveryMetadataRemainsLocalEvenForCustodian() throws Exception {
        HomeTransport home=new HomeTransport(){
            public boolean accepts(jakarta.servlet.http.HttpServletRequest r){return r.isSecure();}
            public String origin(){return "https://192.168.1.2:8443";}
        };
        var filter=new WorkspaceFilter("synthetic-local-workspace-password","",null,home);
        var lan=new MockHttpServletRequest("GET","/api/workspace/records");
        lan.setSecure(true);lan.setRemoteAddr("192.168.1.3");
        var login=new MockHttpServletResponse();
        assertEquals(204,filter.login("synthetic-local-workspace-password",lan,login));
        lan.setCookies(new Cookie("workspace_session",login.getHeader("Set-Cookie").split(";",2)[0].split("=",2)[1]));
        var denied=new MockHttpServletResponse();
        filter.doFilter(lan,denied,new MockFilterChain());assertEquals(403,denied.getStatus());
        var local=new MockHttpServletRequest("GET","/api/workspace/records");local.setServerName("localhost");
        var localLogin=new MockHttpServletResponse();
        assertEquals(204,filter.login("synthetic-local-workspace-password",local,localLogin));
        local.setCookies(new Cookie("workspace_session",localLogin.getHeader("Set-Cookie").split(";",2)[0].split("=",2)[1]));
        var allowed=new MockHttpServletResponse();
        var chain=new MockFilterChain();filter.doFilter(local,allowed,chain);
        assertEquals(200,allowed.getStatus());assertNotNull(chain.getRequest());
    }

    @Test void actualTlsConnectorServesOnlyEncryptedRequests() throws Exception {
        Path store=temp.resolve("server.p12");
        String pass="synthetic-test-store-password";
        String keytool=Path.of(System.getProperty("java.home"),"bin","keytool"+(System.getProperty("os.name").startsWith("Windows")?".exe":"")).toString();
        ProcessBuilder builder=new ProcessBuilder(keytool,"-genkeypair","-alias","server","-keyalg","RSA","-keysize","2048",
            "-dname","CN=localhost","-ext","SAN=ip:127.0.0.1","-validity","2","-storetype","PKCS12",
            "-keystore",store.toString(),"-storepass:env","HF_TEST_STORE_PASSWORD");
        builder.environment().put("HF_TEST_STORE_PASSWORD",pass);
        Process p=builder.redirectErrorStream(true).start();
        String output=new String(p.getInputStream().readAllBytes());
        assertEquals(0,p.waitFor(),output);
        KeyStore keys=KeyStore.getInstance("PKCS12");
        try(var in=Files.newInputStream(store)){keys.load(in,pass.toCharArray());}
        X509Certificate cert=(X509Certificate)keys.getCertificate("server");
        HomeDeviceAccess.validateCertificate(cert,"127.0.0.1");
        assertThrows(IllegalArgumentException.class,()->HomeDeviceAccess.validateCertificate(cert,"192.168.1.1"));
        KeyStore trust=KeyStore.getInstance(KeyStore.getDefaultType());trust.load(null,null);trust.setCertificateEntry("test",cert);
        var tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());tm.init(trust);
        var ssl=SSLContext.getInstance("TLS");ssl.init(null,tm.getTrustManagers(),null);
        try(var socket=new ServerSocket(0,1,InetAddress.getLoopbackAddress())) {
            int port=socket.getLocalPort();socket.close();
            Tomcat tomcat=new Tomcat();tomcat.setBaseDir(temp.resolve("tomcat").toString());tomcat.setPort(0);
            tomcat.getConnector();
            tomcat.getService().addConnector(HomeDeviceListener.connector("127.0.0.1",port,keys,pass.toCharArray()));
            var context=tomcat.addContext("",temp.toString());
            Tomcat.addServlet(context,"test",new jakarta.servlet.http.HttpServlet(){
                @Override protected void doGet(jakarta.servlet.http.HttpServletRequest req,jakarta.servlet.http.HttpServletResponse res) throws java.io.IOException {
                    res.getWriter().write(req.isSecure()?"secure":"insecure");
                }
            });
            context.addServletMappingDecoded("/test","test");
            try {
                tomcat.start();
                var client=HttpClient.newBuilder().sslContext(ssl).connectTimeout(Duration.ofSeconds(5)).build();
                var result=client.send(HttpRequest.newBuilder(URI.create("https://127.0.0.1:"+port+"/test")).GET().build(),HttpResponse.BodyHandlers.ofString());
                assertEquals(200,result.statusCode());assertEquals("secure",result.body());
                try {
                    var plain=client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/test")).GET().build(),HttpResponse.BodyHandlers.ofString());
                    assertNotEquals(200,plain.statusCode());
                } catch(java.io.IOException expected) { }
            } finally {tomcat.stop();tomcat.destroy();}
        }
    }
}
