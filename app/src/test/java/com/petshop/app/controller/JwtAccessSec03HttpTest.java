package com.petshop.app.controller;

import com.petshop.app.model.User;
import com.petshop.app.repository.ResetTokenRepository;
import com.petshop.app.repository.UserRepository;
import com.petshop.app.service.GoogleTokenVerifier;
import com.petshop.app.service.JwtUtil;
import com.petshop.app.service.LoginRateLimiter;
import com.petshop.app.service.NotificationService;
import com.petshop.app.service.RefreshTokenService;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Date;
import java.util.Optional;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * SEC-W03: vencimiento y validación de los access tokens JWT, comprobados por HTTP contra {@code GET /api/auth/me}.
 *
 * DADO un usuario autenticado que recibe un access token, CUANDO intenta entrar a una ruta protegida con un token vencido,
 * inválido o alterado, ENTONCES la API responde 401 y no devuelve información protegida.
 *
 * Usa el AuthController y el JwtUtil reales detrás de MockMvc (sin servidor ni base de datos; el repositorio de usuarios es
 * simulado). Las claves y los datos son ficticios y solo existen en este test. La API recibe el token en el header
 * {@code X-Auth-Token}.
 */
class JwtAccessSec03HttpTest {

    // Claves ficticias, usadas únicamente en esta clase
    private static final String SECRET = "clave-ficticia-sec03-solo-para-tests-0123456789";
    private static final String OTHER_SECRET = "otra-clave-ficticia-sec03-solo-tests-9876543210";

    private static final String USER_ID = "u-sec03";
    private static final String EMAIL = "persona.token@ejemplo.test";
    private static final String NAME = "Persona Con Token";

    private JwtUtil jwtUtil;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        UserRepository users = mock(UserRepository.class);
        when(users.findById(USER_ID)).thenReturn(Optional.of(new User(USER_ID, EMAIL, "hash-ficticio", NAME)));
        jwtUtil = new JwtUtil(SECRET, 60_000);
        AuthController controller = new AuthController(jwtUtil, users, mock(ResetTokenRepository.class), mock(NotificationService.class),
                new LoginRateLimiter(), mock(RefreshTokenService.class), new GoogleTokenVerifier("", keyId -> Optional.empty()));
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    // ---------------------------------------------------------------- duración máxima de 15 minutos

    @Test
    void theAccessTokenLivesAtMostFifteenMinutes() {
        String token = new JwtUtil(SECRET, shippedExpirationMs()).generateToken(USER_ID, EMAIL, "CUSTOMER");

        Claims claims = jwtUtil.parseToken(token);
        long lifetimeSeconds = (claims.getExpiration().getTime() - claims.getIssuedAt().getTime()) / 1000;

        assertThat(lifetimeSeconds).isPositive().isLessThanOrEqualTo(15 * 60);
    }

    @Test
    void theShippedConfigurationDoesNotAllowMoreThanFifteenMinutes() {
        assertThat(shippedExpirationMs()).isPositive().isLessThanOrEqualTo(15 * 60 * 1000L);
    }

    @Test
    void aLongerLifetimeCannotBeConfigured() {
        assertThatThrownBy(() -> new JwtUtil(SECRET, 15 * 60 * 1000L + 1))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("15 minutos");
        assertThatThrownBy(() -> new JwtUtil(SECRET, 0)).isInstanceOf(IllegalStateException.class);
    }

    // ---------------------------------------------------------------- token válido

    @Test
    void aValidTokenAllowsGetAuthMe() throws Exception {
        String token = jwtUtil.generateToken(USER_ID, EMAIL, "CUSTOMER");

        MvcResult result = mvc.perform(get("/api/auth/me").header("X-Auth-Token", token)).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(result)).contains(EMAIL).contains(NAME).doesNotContain("hash-ficticio");
    }

    // ---------------------------------------------------------------- token vencido

    @Test
    void anExpiredTokenGets401AndNoProtectedData() throws Exception {
        String expired = signed(SECRET, "HS256", new Date(System.currentTimeMillis() - 3_600_000), new Date(System.currentTimeMillis() - 1_800_000));

        assertRejected(expired);
    }

    @Test
    void aTokenIssuedByTheApplicationItselfIsRejectedOnceItExpires() throws Exception {
        // Token real emitido por la aplicación con vida de 1 ms; el vencimiento de JWT tiene precisión de segundos
        String token = new JwtUtil(SECRET, 1).generateToken(USER_ID, EMAIL, "CUSTOMER");
        Thread.sleep(2_100);

        assertRejected(token);
    }

    // ---------------------------------------------------------------- firma inválida o alterada

    @Test
    void aTokenSignedWithAnotherKeyIsRejected() throws Exception {
        String forged = signed(OTHER_SECRET, "HS256", new Date(), new Date(System.currentTimeMillis() + 600_000));

        assertRejected(forged);
    }

    @Test
    void aTokenWithTheSignatureReplacedByGarbageIsRejected() throws Exception {
        String[] parts = jwtUtil.generateToken(USER_ID, EMAIL, "CUSTOMER").split("\\.");

        assertRejected(parts[0] + "." + parts[1] + "." + b64("firma-falsa-ficticia"));
    }

    @Test
    void aValidSignatureOverAModifiedPayloadIsRejected() throws Exception {
        String[] parts = jwtUtil.generateToken(USER_ID, EMAIL, "CUSTOMER").split("\\.");
        String forgedPayload = b64("{\"sub\":\"" + USER_ID + "\",\"role\":\"ADMIN\",\"exp\":" + (System.currentTimeMillis() / 1000 + 3600) + "}");

        assertRejected(parts[0] + "." + forgedPayload + "." + parts[2]);
    }

    // ---------------------------------------------------------------- token sin firma

    @Test
    void anUnsignedTokenWithAlgNoneIsRejected() throws Exception {
        String header = b64("{\"alg\":\"none\",\"typ\":\"JWT\"}");
        String payload = b64("{\"sub\":\"" + USER_ID + "\",\"role\":\"ADMIN\",\"exp\":" + (System.currentTimeMillis() / 1000 + 3600) + "}");

        assertRejected(header + "." + payload + ".");
        assertRejected(header + "." + payload);
    }

    @Test
    void aTokenWhoseSignatureWasStrippedIsRejected() throws Exception {
        String[] parts = jwtUtil.generateToken(USER_ID, EMAIL, "CUSTOMER").split("\\.");

        assertRejected(parts[0] + "." + parts[1] + ".");
        assertRejected(parts[0] + "." + parts[1]);
    }

    // ---------------------------------------------------------------- otros valores inválidos

    @Test
    void missingEmptyAndMalformedTokensAreRejected() throws Exception {
        assertThat(mvc.perform(get("/api/auth/me")).andReturn().getResponse().getStatus()).as("sin header").isEqualTo(401);
        assertRejected("");
        assertRejected("   ");
        assertRejected("no-es-un-jwt");
        assertRejected("a.b.c");
        assertRejected("Bearer " + jwtUtil.generateToken(USER_ID, EMAIL, "CUSTOMER"));
    }

    @Test
    void aValidTokenOfAnUserThatNoLongerExistsGets401() throws Exception {
        assertRejected(jwtUtil.generateToken("u-borrado", "borrado@ejemplo.test", "CUSTOMER"));
    }

    // ---------------------------------------------------------------- utilidades

    /** 401 y una respuesta que no contiene nada del usuario ni del token. */
    private void assertRejected(String token) throws Exception {
        MvcResult result = mvc.perform(get("/api/auth/me").header("X-Auth-Token", token)).andReturn();

        assertThat(result.getResponse().getStatus()).as("estado HTTP con el token %s", abbreviate(token)).isEqualTo(401);
        String body = body(result);
        assertThat(body).contains("No autorizado").doesNotContain(EMAIL).doesNotContain(NAME).doesNotContain(USER_ID);
        if (!token.isBlank()) {
            assertThat(body).as("la respuesta no repite el token").doesNotContain(token.trim());
        }
        assertThat(body).doesNotContain("Exception").doesNotContain("io.jsonwebtoken");
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private static String signed(String secret, String alg, Date issuedAt, Date expiration) {
        return Jwts.builder().subject(USER_ID).claim("email", EMAIL).claim("role", "CUSTOMER")
                .issuedAt(issuedAt).expiration(expiration)
                .signWith(Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8))).compact();
    }

    private static String b64(String text) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String abbreviate(String token) {
        return token.length() > 24 ? token.substring(0, 24) + "…" : token;
    }

    /** Lee petshop.jwt.expiration-ms del application.properties que se publica con la aplicación. */
    private static long shippedExpirationMs() {
        try (InputStream in = JwtAccessSec03HttpTest.class.getResourceAsStream("/application.properties")) {
            Properties properties = new Properties();
            properties.load(in);
            return Long.parseLong(properties.getProperty("petshop.jwt.expiration-ms").trim());
        } catch (Exception e) {
            throw new AssertionError("No se pudo leer petshop.jwt.expiration-ms de application.properties", e);
        }
    }
}
