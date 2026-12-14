package com.example.sdlc.identity;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** JWKS 端点：缓存、Cache-Control、ETag/304、配置变更失效、配置错误不固化 */
class JwksControllerTest {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    private static String publicBase64(KeyPair pair) {
        return Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
    }

    private static KeyPair rsa() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    void 响应带CacheControl与ETag且条件请求返回304() throws Exception {
        KeyPair pair = rsa();
        IdentityProperties props = new IdentityProperties();
        props.setVerificationKeys("k1=" + publicBase64(pair));
        props.setJwksCacheSeconds(300);
        JwksController controller = new JwksController(props, Clock.fixed(NOW, ZoneOffset.UTC));

        ResponseEntity<Map<String, Object>> first = controller.jwks(null);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(first.getHeaders().getCacheControl()).isNotNull()
                .contains("max-age=300").contains("public");
        String etag = first.getHeaders().getETag();
        assertThat(etag).isNotBlank().startsWith("\"");
        assertThat(((java.util.List<?>) first.getBody().get("keys"))).hasSize(1);

        ResponseEntity<Map<String, Object>> cached = controller.jwks(etag);
        assertThat(cached.getStatusCode()).isEqualTo(HttpStatus.NOT_MODIFIED);
        assertThat(cached.getBody()).isNull();
        assertThat(cached.getHeaders().getETag()).isEqualTo(etag);

        assertThat(controller.jwks("W/" + etag).getStatusCode()).isEqualTo(HttpStatus.NOT_MODIFIED);
        assertThat(controller.jwks("*").getStatusCode()).isEqualTo(HttpStatus.NOT_MODIFIED);
        assertThat(controller.jwks("\"other\"").getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void 配置变更让缓存立即失效_即使没到TTL() throws Exception {
        KeyPair a = rsa();
        KeyPair b = rsa();
        IdentityProperties props = new IdentityProperties();
        props.setVerificationKeys("k1=" + publicBase64(a));
        props.setJwksCacheSeconds(3600);
        JwksController controller = new JwksController(props, Clock.fixed(NOW, ZoneOffset.UTC));

        String firstEtag = controller.jwks(null).getHeaders().getETag();
        props.setVerificationKeys("k2=" + publicBase64(b));

        ResponseEntity<Map<String, Object>> second = controller.jwks(null);
        assertThat(second.getHeaders().getETag()).isNotEqualTo(firstEtag);
        assertThat(second.getHeaders().getETag()).isNotEqualTo(firstEtag);
        Map<?, ?> jwk = (Map<?, ?>) ((java.util.List<?>) second.getBody().get("keys")).get(0);
        assertThat(jwk.get("kid")).isEqualTo("k2");
    }

    @Test
    void TTL到期后重新解析() throws Exception {
        KeyPair pair = rsa();
        IdentityProperties props = new IdentityProperties();
        props.setVerificationKeys("k1=" + publicBase64(pair));
        props.setJwksCacheSeconds(10);
        MutableClock clock = new MutableClock(NOW);
        JwksController controller = new JwksController(props, clock);

        controller.jwks(null);
        clock.now = NOW.plusSeconds(11);
        assertThat(controller.jwks(null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(controller.jwks(null).getHeaders().getETag()).isNotBlank();
    }

    @Test
    void 配置错误返回空keys且不写缓存() throws Exception {
        KeyPair pair = rsa();
        IdentityProperties props = new IdentityProperties();
        props.setVerificationKeys("bad=not-base64!!!");
        JwksController controller = new JwksController(props, Clock.fixed(NOW, ZoneOffset.UTC));

        assertThat((java.util.List<?>) controller.jwks(null).getBody().get("keys")).isEmpty();

        props.setVerificationKeys("k1=" + publicBase64(pair));
        assertThat((java.util.List<?>) controller.jwks(null).getBody().get("keys")).hasSize(1);
    }

    @Test
    void 关闭进程内缓存后仍正常响应_304语义不变且不写缓存() throws Exception {
        KeyPair pair = rsa();
        IdentityProperties props = new IdentityProperties();
        props.setVerificationKeys("k1=" + publicBase64(pair));
        props.setJwksCacheSeconds(3600);
        props.setJwksCacheEnabled(false);
        JwksController controller = new JwksController(props, Clock.fixed(NOW, ZoneOffset.UTC));

        ResponseEntity<Map<String, Object>> first = controller.jwks(null);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((java.util.List<?>) first.getBody().get("keys")).hasSize(1);
        assertThat(controller.jwks(first.getHeaders().getETag()).getStatusCode())
                .isEqualTo(HttpStatus.NOT_MODIFIED);
        // 反射看内部字段，是为了确认"关掉缓存"确实不写进程内缓存，而不只是响应碰巧一样
        java.lang.reflect.Field field = JwksController.class.getDeclaredField("cached");
        field.setAccessible(true);
        assertThat(field.get(controller)).isNull();
    }

    @Test
    void 关闭缓存后配置变更同样立即生效() throws Exception {
        KeyPair a = rsa();
        KeyPair b = rsa();
        IdentityProperties props = new IdentityProperties();
        props.setVerificationKeys("k1=" + publicBase64(a));
        props.setJwksCacheEnabled(false);
        JwksController controller = new JwksController(props, Clock.fixed(NOW, ZoneOffset.UTC));

        String firstEtag = controller.jwks(null).getHeaders().getETag();
        props.setVerificationKeys("k2=" + publicBase64(b));

        ResponseEntity<Map<String, Object>> second = controller.jwks(null);
        assertThat(second.getHeaders().getETag()).isNotEqualTo(firstEtag);
        Map<?, ?> jwk = (Map<?, ?>) ((java.util.List<?>) second.getBody().get("keys")).get(0);
        assertThat(jwk.get("kid")).isEqualTo("k2");
    }

    @Test
    void 无任何配置时返回空keys但仍有缓存头() {
        JwksController controller = new JwksController(new IdentityProperties(),
                Clock.fixed(NOW, ZoneOffset.UTC));

        ResponseEntity<Map<String, Object>> response = controller.jwks(null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((java.util.List<?>) response.getBody().get("keys")).isEmpty();
        assertThat(response.getHeaders().getCacheControl()).isNotNull();
        assertThat(response.getHeaders().getETag()).isNotBlank();
    }
}
