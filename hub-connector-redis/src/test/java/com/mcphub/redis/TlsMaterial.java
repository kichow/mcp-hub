package com.mcphub.redis;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * 测试用的 TLS 材料：用 JDK 自带的 keytool 生成一个 CA 和由它签发的服务端证书（只含 IP 127.0.0.1），
 * 私钥转成 PKCS#8 PEM 交给 Redis。
 */
final class TlsMaterial {

    final String caPem;
    final String serverCertPem;
    final String serverKeyPem;

    private TlsMaterial(String caPem, String serverCertPem, String serverKeyPem) {
        this.caPem = caPem;
        this.serverCertPem = serverCertPem;
        this.serverKeyPem = serverKeyPem;
    }

    static TlsMaterial generate() {
        try {
            Path dir = Files.createTempDirectory("redis-tls");
            String pass = "changeit";
            keytool(dir, "-genkeypair", "-alias", "ca", "-keyalg", "EC", "-groupname", "secp256r1", "-dname",
                    "CN=mcp-hub-test-ca", "-ext", "bc:c", "-validity", "2", "-keystore", "ca.p12", "-storetype",
                    "PKCS12", "-storepass", pass);
            keytool(dir, "-exportcert", "-alias", "ca", "-keystore", "ca.p12", "-storepass", pass, "-rfc", "-file",
                    "ca.pem");
            keytool(dir, "-genkeypair", "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1", "-dname",
                    "CN=redis-test", "-validity", "2", "-keystore", "server.p12", "-storetype", "PKCS12",
                    "-storepass", pass);
            keytool(dir, "-certreq", "-alias", "server", "-keystore", "server.p12", "-storepass", pass, "-file",
                    "server.csr");
            keytool(dir, "-gencert", "-alias", "ca", "-keystore", "ca.p12", "-storepass", pass, "-infile",
                    "server.csr", "-outfile", "server.pem", "-rfc", "-ext", "san=ip:127.0.0.1", "-validity", "2");
            KeyStore ks = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(dir.resolve("server.p12"))) {
                ks.load(in, pass.toCharArray());
            }
            PrivateKey key = (PrivateKey) ks.getKey("server", pass.toCharArray());
            String keyPem = "-----BEGIN PRIVATE KEY-----\n"
                    + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(key.getEncoded())
                    + "\n-----END PRIVATE KEY-----\n";
            return new TlsMaterial(Files.readString(dir.resolve("ca.pem")), Files.readString(dir.resolve("server.pem")),
                    keyPem);
        } catch (Exception e) {
            throw new IllegalStateException("生成测试证书失败", e);
        }
    }

    private static void keytool(Path dir, String... args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (p.waitFor() != 0) {
            throw new IllegalStateException("keytool 失败：" + out);
        }
    }
}
