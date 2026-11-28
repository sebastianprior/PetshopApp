package com.petshop.app.controller;

import com.petshop.app.model.RefreshToken;
import com.petshop.app.model.User;
import com.petshop.app.repository.RefreshTokenRepository;
import com.petshop.app.repository.ResetTokenRepository;
import com.petshop.app.repository.UserRepository;
import com.petshop.app.service.GoogleTokenVerifier;
import com.petshop.app.service.JwtUtil;
import com.petshop.app.service.LoginRateLimiter;
import com.petshop.app.service.NotificationService;
import com.petshop.app.service.RefreshTokenService;
import com.petshop.app.service.TokenHasher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyIterable;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * SEC-W04: revocación del refresh token después del logout.
 *
 * DADO un usuario autenticado con un refresh token válido, CUANDO hace {@code POST /api/auth/logout} y después intenta usar
 * ese mismo refresh token en {@code POST /api/auth/refresh}, ENTONCES el servidor responde 401 y no emite credenciales nuevas.
 *
 * Usa los endpoints y los formatos JSON reales ({@code {"email","password"}}, {@code {"refreshToken"}}) con el AuthController
 * y el RefreshTokenService reales detrás de MockMvc. La "base de datos" es un mapa en memoria que hace de tabla
 * {@code refresh_tokens}; el usuario y su contraseña son ficticios. Los tests no imprimen tokens.
 */
class RefreshRevocationSec04Test {

    private static final String JWT_SECRET = "clave-ficticia-sec04-solo-para-tests-0123456789";
    private static final String EMAIL = "persona.sesion@ejemplo.test";
    private static final String PASSWORD = "Clave-Ficticia-SEC04-5521";
    private static final Pattern REFRESH_FIELD = Pattern.compile("\"refreshToken\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern ACCESS_FIELD = Pattern.compile("\"token\"\\s*:\\s*\"([^\"]+)\"");

    /** La tabla refresh_tokens, por hash. */
    private final Map<String, RefreshToken> table = new ConcurrentHashMap<>();
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        RefreshTokenRepository repository = mock(RefreshTokenRepository.class);
        when(repository.save(any(RefreshToken.class))).thenAnswer(invocation -> {
            RefreshToken token = invocation.getArgument(0);
            table.put(token.tokenHash, token);
            return token;
        });
        when(repository.saveAll(anyIterable())).thenAnswer(invocation -> {
            Iterable<RefreshToken> tokens = invocation.getArgument(0);
            tokens.forEach(token -> table.put(token.tokenHash, token));
            return tokens;
        });
        when(repository.findById(anyString())).thenAnswer(invocation -> Optional.ofNullable(table.get((String) invocation.getArgument(0))));
        when(repository.findByUserId(anyString())).thenAnswer(invocation ->
                new ArrayList<>(table.values().stream().filter(t -> t.userId.equals(invocation.getArgument(0))).toList()));

        UserRepository users = mock(UserRepository.class);
        User user = new User("u-sec04", EMAIL, new BCryptPasswordEncoder().encode(PASSWORD), "Persona Con Sesión");
        when(users.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(users.findById("u-sec04")).thenReturn(Optional.of(user));

        JwtUtil jwtUtil = new JwtUtil(JWT_SECRET, 60_000);
        AuthController controller = new AuthController(jwtUtil, users, mock(ResetTokenRepository.class), mock(NotificationService.class),
                new LoginRateLimiter(), new RefreshTokenService(repository, 604_800_000L),
                new GoogleTokenVerifier("", keyId -> Optional.empty()));
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    // ---------------------------------------------------------------- el criterio

    @Test
    void afterLogoutTheSameRefreshTokenGets401AndNoNewCredentialsAreIssued() throws Exception {
        // 1-2. Inicio de sesión real y refresh token recibido
        MvcResult login = postJson("/api/auth/login", "{\"email\":\"" + EMAIL + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(login.getResponse().getStatus()).isEqualTo(200);
        String refreshToken = field(REFRESH_FIELD, login);
        assertThat(refreshToken).isNotBlank();
        int rowsBefore = table.size();
        assertThat(table.get(TokenHasher.hash(refreshToken)).revoked).as("antes del logout el token está activo").isFalse();

        // 3. Logout
        MvcResult logout = postJson("/api/auth/logout", "{\"refreshToken\":\"" + refreshToken + "\"}");
        assertThat(logout.getResponse().getStatus()).isEqualTo(200);
        assertThat(table.get(TokenHasher.hash(refreshToken)).revoked).as("el logout lo marca como revocado").isTrue();

        // 4-5. Intento de renovar con el token revocado: 401
        MvcResult refresh = postJson("/api/auth/refresh", "{\"refreshToken\":\"" + refreshToken + "\"}");
        assertThat(refresh.getResponse().getStatus()).isEqualTo(401);

        // 6. No se emitió nada: ni en la respuesta ni en la tabla
        String body = body(refresh);
        assertThat(body).contains("Sesión expirada").doesNotContain("\"token\"").doesNotContain("refreshToken").doesNotContain(refreshToken);
        assertThat(table).as("no se crearon filas nuevas en refresh_tokens").hasSize(rowsBefore);
    }

    @Test
    void controlBeforeLogoutTheRefreshWorksSoTheRevocationIsWhatCausesTheFailure() throws Exception {
        String refreshToken = field(REFRESH_FIELD, loginOk());

        MvcResult refresh = postJson("/api/auth/refresh", "{\"refreshToken\":\"" + refreshToken + "\"}");

        assertThat(refresh.getResponse().getStatus()).isEqualTo(200);
        assertThat(field(ACCESS_FIELD, refresh)).isNotBlank();
        assertThat(field(REFRESH_FIELD, refresh)).isNotBlank().isNotEqualTo(refreshToken);   // rotación: llega uno nuevo
    }

    @Test
    void theNewTokenOfARotationAlsoDiesWithItsLogout() throws Exception {
        String first = field(REFRESH_FIELD, loginOk());
        String second = field(REFRESH_FIELD, postJson("/api/auth/refresh", "{\"refreshToken\":\"" + first + "\"}"));

        postJson("/api/auth/logout", "{\"refreshToken\":\"" + second + "\"}");

        assertThat(postJson("/api/auth/refresh", "{\"refreshToken\":\"" + second + "\"}").getResponse().getStatus()).isEqualTo(401);
    }

    // ---------------------------------------------------------------- bordes

    @Test
    void thedatabaseNeverHoldsTheTokenItselfOnlyItsHash() throws Exception {
        String refreshToken = field(REFRESH_FIELD, loginOk());

        assertThat(table.keySet()).doesNotContain(refreshToken);
        assertThat(table.keySet()).contains(TokenHasher.hash(refreshToken));
    }

    @Test
    void logoutIsIdempotentAndNeverFailsWithAnUnknownOrMissingToken() throws Exception {
        String refreshToken = field(REFRESH_FIELD, loginOk());

        assertThat(postJson("/api/auth/logout", "{\"refreshToken\":\"" + refreshToken + "\"}").getResponse().getStatus()).isEqualTo(200);
        assertThat(postJson("/api/auth/logout", "{\"refreshToken\":\"" + refreshToken + "\"}").getResponse().getStatus()).as("segundo logout").isEqualTo(200);
        assertThat(postJson("/api/auth/logout", "{\"refreshToken\":\"desconocido-ficticio\"}").getResponse().getStatus()).isEqualTo(200);
        assertThat(postJson("/api/auth/logout", "{}").getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    void unknownBlankOrMissingRefreshTokensGet401() throws Exception {
        assertThat(postJson("/api/auth/refresh", "{\"refreshToken\":\"desconocido-ficticio\"}").getResponse().getStatus()).isEqualTo(401);
        assertThat(postJson("/api/auth/refresh", "{\"refreshToken\":\"\"}").getResponse().getStatus()).isEqualTo(401);
        assertThat(postJson("/api/auth/refresh", "{}").getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    void replayingARevokedTokenAlsoRevokesTheUsersOtherSessions() throws Exception {
        // Comportamiento de diseño (detección de robo): presentar un token ya revocado cierra todas las sesiones de esa persona
        String deviceA = field(REFRESH_FIELD, loginOk());
        String deviceB = field(REFRESH_FIELD, loginOk());
        postJson("/api/auth/logout", "{\"refreshToken\":\"" + deviceA + "\"}");
        assertThat(table.get(TokenHasher.hash(deviceB)).revoked).as("el logout de A no toca a B").isFalse();

        postJson("/api/auth/refresh", "{\"refreshToken\":\"" + deviceA + "\"}");   // alguien reutiliza el token de A

        assertThat(table.get(TokenHasher.hash(deviceB)).revoked).isTrue();
        assertThat(postJson("/api/auth/refresh", "{\"refreshToken\":\"" + deviceB + "\"}").getResponse().getStatus()).isEqualTo(401);
    }

    /**
     * HALLAZGO SEC-W04-H1 (documenta el comportamiento ACTUAL, no el deseado): el logout solo revoca el refresh token; el
     * access token ya emitido sigue valiendo hasta que vence (como máximo 15 minutos). Si se agrega una lista de revocación,
     * este test debe cambiar para exigir 401.
     */
    @Test
    void currentBehaviorTheAccessTokenKeepsWorkingAfterLogoutUntilItExpires() throws Exception {
        MvcResult login = loginOk();
        String accessToken = field(ACCESS_FIELD, login);
        String refreshToken = field(REFRESH_FIELD, login);

        postJson("/api/auth/logout", "{\"refreshToken\":\"" + refreshToken + "\"}");

        MvcResult me = mvc.perform(get("/api/auth/me").header("X-Auth-Token", accessToken)).andReturn();
        assertThat(me.getResponse().getStatus()).isEqualTo(200);
    }

    // ---------------------------------------------------------------- utilidades

    private MvcResult loginOk() throws Exception {
        MvcResult login = postJson("/api/auth/login", "{\"email\":\"" + EMAIL + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(login.getResponse().getStatus()).isEqualTo(200);
        return login;
    }

    private MvcResult postJson(String path, String json) throws Exception {
        return mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(json)).andReturn();
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private static String field(Pattern pattern, MvcResult result) throws Exception {
        Matcher matcher = pattern.matcher(body(result));
        assertThat(matcher.find()).as("la respuesta debe traer el campo %s", pattern.pattern().substring(0, 14)).isTrue();
        return matcher.group(1);
    }
}
