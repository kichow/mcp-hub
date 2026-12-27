package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;

class AdminPageIT extends AdminApiTestBase {

    @Test
    void adminRootServesIndex() {
        for (String path : new String[] {"/admin", "/admin/"}) {
            Resp r = raw(HttpMethod.GET, path, null, null);
            assertEquals(200, r.status(), path);
            assertTrue(r.headers().getFirst(HttpHeaders.CONTENT_TYPE).startsWith("text/html"), path);
            assertTrue(r.body().contains("<!-- admin-ui -->"), path);
        }
    }

    @Test
    void indexPageIsNotCached() {
        for (String path : new String[] {"/admin", "/admin/", "/admin/index.html"}) {
            Resp r = raw(HttpMethod.GET, path, null, null);
            assertEquals(200, r.status(), path);
            String cacheControl = r.headers().getFirst(HttpHeaders.CACHE_CONTROL);
            assertTrue(cacheControl != null && cacheControl.contains("no-cache"), path + " -> " + cacheControl);
        }
    }

    @Test
    void apiStillProtected() {
        assertEquals(401, raw(HttpMethod.GET, "/admin/api/me", null, null).status());
    }

    private static void assertSecurityHeaders(Resp r, String what) {
        assertEquals("DENY", r.headers().getFirst("X-Frame-Options"), what);
        assertEquals("frame-ancestors 'none'", r.headers().getFirst("Content-Security-Policy"), what);
        assertEquals("nosniff", r.headers().getFirst("X-Content-Type-Options"), what);
        assertEquals("same-origin", r.headers().getFirst("Referrer-Policy"), what);
    }

    @Test
    void c17SecurityHeadersOnAdminPagesAndApi() {
        for (String path : new String[] {"/admin", "/admin/", "/admin/index.html", "/admin/assets/app-test1234.js"}) {
            Resp r = raw(HttpMethod.GET, path, null, null);
            assertEquals(200, r.status(), path);
            assertSecurityHeaders(r, path);
        }
        // 接口的 401 响应也带
        assertSecurityHeaders(raw(HttpMethod.GET, "/admin/api/me", null, null), "/admin/api/me");
    }

    @Test
    void c18IndexUsesContentEtagWithoutLastModified() {
        Resp first = raw(HttpMethod.GET, "/admin/index.html", null, null);
        String etag = first.headers().getETag();
        assertNotNull(etag, first.headers().toString());
        assertNull(first.headers().getFirst(HttpHeaders.LAST_MODIFIED));
        // 经 /admin 和 /admin/ 转发的也是同一个 ETag，带上它再请求得到 304
        for (String path : new String[] {"/admin", "/admin/", "/admin/index.html"}) {
            assertEquals(etag, raw(HttpMethod.GET, path, null, null).headers().getETag(), path);
            assertEquals(304, raw(HttpMethod.GET, path, null, null, HttpHeaders.IF_NONE_MATCH, etag).status(), path);
        }
    }

    @Test
    void c18EtagFollowsContent() {
        String a = AdminResourceConfig.contentEtag(new ByteArrayResource("<html>v1</html>".getBytes()));
        String b = AdminResourceConfig.contentEtag(new ByteArrayResource("<html>v2</html>".getBytes()));
        assertNotEquals(a, b);
        assertEquals(a, AdminResourceConfig.contentEtag(new ByteArrayResource("<html>v1</html>".getBytes())));
    }

    @Test
    void c18HashedAssetsCachedForAYearAndGzipped() throws Exception {
        Resp r = raw(HttpMethod.GET, "/admin/assets/app-test1234.js", null, null);
        assertEquals(200, r.status());
        String cacheControl = r.headers().getFirst(HttpHeaders.CACHE_CONTROL);
        assertTrue(cacheControl != null && cacheControl.contains("max-age=31536000")
                && cacheControl.contains("immutable"), cacheControl);
        // RestClient 会自动解压并去掉 Content-Encoding，这里用不解压的 JDK HttpClient 看原始响应头
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<byte[]> gz = client.send(HttpRequest.newBuilder(
                            URI.create("http://localhost:" + port + "/admin/assets/app-test1234.js"))
                    .header(HttpHeaders.ACCEPT_ENCODING, "gzip").build(), HttpResponse.BodyHandlers.ofByteArray());
            assertEquals("gzip", gz.headers().firstValue(HttpHeaders.CONTENT_ENCODING).orElse(null),
                    gz.headers().toString());
            String js = new String(new GZIPInputStream(new ByteArrayInputStream(gz.body())).readAllBytes(),
                    StandardCharsets.UTF_8);
            assertTrue(js.contains("asset-line-199"));
        }
    }
}
