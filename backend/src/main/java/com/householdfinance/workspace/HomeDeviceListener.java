package com.householdfinance.workspace;

import org.apache.catalina.connector.Connector;
import org.apache.tomcat.util.net.SSLHostConfig;
import org.apache.tomcat.util.net.SSLHostConfigCertificate;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.context.annotation.*;

@Configuration
public class HomeDeviceListener {
    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> homeConnector(HomeDeviceAccess home) {
        return factory -> {
            if(!home.enabled()) return;
            factory.addAdditionalConnectors(connector(home.address(),home.port(),home.keys(),home.password()));
        };
    }
    static Connector connector(String address,int port,java.security.KeyStore keys,char[] password) {
            Connector connector=new Connector("org.apache.coyote.http11.Http11NioProtocol");
            connector.setPort(port);
            connector.setProperty("address",address);
            connector.setScheme("https");
            connector.setSecure(true);
            connector.setProperty("SSLEnabled","true");
            SSLHostConfig tls=new SSLHostConfig();
            tls.setProtocols("TLSv1.2,TLSv1.3");
            SSLHostConfigCertificate cert=new SSLHostConfigCertificate(tls,SSLHostConfigCertificate.Type.UNDEFINED);
            cert.setCertificateKeystore(keys);
            cert.setCertificateKeystoreType("PKCS12");
            cert.setCertificateKeystorePassword(new String(password));
            cert.setCertificateKeyAlias("server");
            tls.addCertificate(cert);
            connector.addSslHostConfig(tls);
            return connector;
    }
}
