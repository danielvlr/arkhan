package io.outageexplorer.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

class AuthenticationTest extends ApiTestSupport {

    @ParameterizedTest
    @CsvSource({
        "GET, /api/me",
        "GET, /api/status",
        "GET, /api/datasets",
        "GET, /api/datasets/fact_national_outage",
        "GET, /api/datasets/fact_national_outage/rows",
        "POST, /api/query",
        "POST, /api/refresh",
        "GET, /api/refresh",
        "GET, /api/refresh/some-id",
        "GET, /api/does-not-exist",
    })
    void everyEndpointRefusesARequestWithoutAToken(String method, String path) throws Exception {
        MockHttpServletRequestBuilder request = method.equals("GET") ? get(path)
                : post(path).contentType(MediaType.APPLICATION_JSON).content("{\"sql\":\"SELECT 1\"}");

        MvcResult result = mvc.perform(request).andReturn();

        assertThat(status(result)).isEqualTo(401);
        assertThat(errorCode(result)).isEqualTo("UNAUTHENTICATED");
    }

    @Test
    void healthProbeIsOpenAndSaysNothingElse() throws Exception {
        MvcResult result = mvc.perform(get("/actuator/health")).andReturn();

        assertThat(status(result)).isEqualTo(200);
        assertThat(result.getResponse().getContentAsString()).isEqualTo("{\"status\":\"UP\"}");
        assertThat(status(mvc.perform(get("/actuator/env")).andReturn())).isEqualTo(401);
    }

    @Test
    void loginReturnsATokenThatWorksAndTheUsersRole() throws Exception {
        MvcResult login = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"analyst\",\"password\":\"analyst-demo\"}")).andReturn();

        assertThat(status(login)).isEqualTo(200);
        assertThat(body(login).path("user").path("role").asText()).isEqualTo("ANALYST");
        assertThat(body(login).path("user").path("canRefresh").asBoolean()).isFalse();
        String token = body(login).path("token").asText();
        MvcResult me = mvc.perform(get("/api/me").header("Authorization", "Bearer " + token)).andReturn();
        assertThat(body(me).path("username").asText()).isEqualTo("analyst");
    }

    @ParameterizedTest
    @CsvSource({"analyst, wrong", "nobody, analyst-demo", "ADMIN, admin-demo"})
    void wrongCredentialsGetTheSameAnswerWhateverIsWrong(String username, String password) throws Exception {
        MvcResult result = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("username", username, "password", password)))).andReturn();

        assertThat(status(result)).isEqualTo(401);
        assertThat(body(result).path("error").path("message").asText()).isEqualTo("Wrong username or password");
    }

    @Test
    void loginWithoutAPasswordIsABadRequest() throws Exception {
        MvcResult result = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"analyst\"}")).andReturn();

        assertThat(status(result)).isEqualTo(400);
        assertThat(errorCode(result)).isEqualTo("INVALID_REQUEST");
    }

    @Test
    void viewerTokenEditedToSayAdminIsRejected() throws Exception {
        String[] parts = token("viewer").split("\\.");
        String payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        String forgedPayload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.replace("VIEWER", "ADMIN").getBytes(StandardCharsets.UTF_8));
        String forged = parts[0] + "." + forgedPayload + "." + parts[2];
        // The application context is shared with the refresh tests, which may already have run.
        int loadsBefore = refreshRunner.loads.get();

        MvcResult result = mvc.perform(post("/api/refresh").header("Authorization", "Bearer " + forged)).andReturn();

        assertThat(status(result)).isEqualTo(401);
        assertThat(refreshRunner.loads.get()).isEqualTo(loadsBefore);
    }

    @Test
    void tokenSignedWithAnotherKeyIsRejected() throws Exception {
        String foreign = sign("another-secret-of-at-least-32-bytes-long!!", Instant.now().plusSeconds(600));

        assertThat(status(mvc.perform(get("/api/datasets").header("Authorization", "Bearer " + foreign)).andReturn()))
                .isEqualTo(401);
    }

    @Test
    void expiredTokenIsRejected() throws Exception {
        String expired = sign(TOKEN_SECRET, Instant.now().minusSeconds(3600));

        assertThat(status(mvc.perform(get("/api/datasets").header("Authorization", "Bearer " + expired)).andReturn()))
                .isEqualTo(401);
    }

    @Test
    void unsignedTokenIsRejected() throws Exception {
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
        String none = b64.encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8)) + "."
                + b64.encodeToString(("{\"sub\":\"admin\",\"role\":\"ADMIN\",\"exp\":"
                        + Instant.now().plusSeconds(600).getEpochSecond() + "}").getBytes(StandardCharsets.UTF_8)) + ".";

        assertThat(status(mvc.perform(get("/api/datasets").header("Authorization", "Bearer " + none)).andReturn()))
                .isEqualTo(401);
    }

    private static String sign(String secret, Instant expiresAt) {
        NimbusJwtEncoder encoder = new NimbusJwtEncoder(new ImmutableSecret<>(
                new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256")));
        JwtClaimsSet claims = JwtClaimsSet.builder().subject("admin").claim("role", "ADMIN")
                .issuedAt(expiresAt.minusSeconds(7200)).expiresAt(expiresAt).build();
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
    }
}
