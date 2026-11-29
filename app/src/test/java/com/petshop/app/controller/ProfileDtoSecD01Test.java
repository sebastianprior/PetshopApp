package com.petshop.app.controller;

import com.petshop.app.dto.UserDTO;
import com.petshop.app.model.User;
import com.petshop.app.repository.ResetTokenRepository;
import com.petshop.app.repository.UserRepository;
import com.petshop.app.service.GoogleTokenVerifier;
import com.petshop.app.service.JwtUtil;
import com.petshop.app.service.LoginRateLimiter;
import com.petshop.app.service.NotificationService;
import com.petshop.app.service.RefreshTokenService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * SEC-D01: exposición mínima de datos personales mediante DTOs.
 *
 * DADO un usuario autenticado, CUANDO consulta {@code GET /api/auth/me}, ENTONCES la API devuelve solo los campos autorizados
 * de su perfil y nunca contraseñas, hashes, tokens de recuperación ni secretos internos.
 *
 * Usa el AuthController y el JwtUtil reales detrás de MockMvc, con un usuario ficticio cuya entidad tiene cargados todos los
 * campos, incluido el hash de su contraseña. El repositorio es simulado; no se usa ningún dato personal real.
 */
class ProfileDtoSecD01Test {

    private static final String SECRET = "clave-ficticia-secd01-solo-para-tests-0123456789";
    private static final String PASSWORD = "Ficticia-SECD01-Clave-6619";
    private static final String PASSWORD_HASH = new BCryptPasswordEncoder().encode(PASSWORD);

    private static final String USER_ID = "u-sec-d01";
    private static final String EMAIL = "perfil.ficticio@ejemplo.test";
    private static final String NAME = "Persona Ficticia De Perfil";

    /** Los únicos campos que un usuario autenticado puede ver de su perfil. */
    private static final Set<String> AUTHORIZED_FIELDS = Set.of("id", "email", "name", "role", "active", "authProvider");

    private final JsonMapper json = JsonMapper.builder().build();
    private JwtUtil jwtUtil;
    private User entity;
    private MockMvc mvc;
    private String token;

    @BeforeEach
    void setUp() {
        // 1. Usuario ficticio con TODA la entidad cargada, incluido el hash de su contraseña
        entity = new User(USER_ID, EMAIL, PASSWORD_HASH, NAME);
        entity.role = "CUSTOMER";
        entity.active = true;
        entity.authProvider = null;

        UserRepository users = mock(UserRepository.class);
        when(users.findById(USER_ID)).thenReturn(Optional.of(entity));
        when(users.findByEmail(EMAIL)).thenReturn(Optional.of(entity));
        when(users.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
        jwtUtil = new JwtUtil(SECRET, 60_000);
        token = jwtUtil.generateToken(USER_ID, EMAIL, "CUSTOMER");
        RefreshTokenService refreshTokens = mock(RefreshTokenService.class);
        when(refreshTokens.issue(any())).thenReturn("refresh-ficticio");
        AuthController controller = new AuthController(jwtUtil, users, mock(ResetTokenRepository.class), mock(NotificationService.class),
                new LoginRateLimiter(), refreshTokens, new GoogleTokenVerifier("", keyId -> Optional.empty()));
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    // ---------------------------------------------------------------- el criterio: GET /api/auth/me

    @Test
    void meReturnsOnlyTheAuthorizedFieldsOfTheProfileAndNothingConfidential() throws Exception {
        // 2-3. Consulta con una sesión válida: 200
        MvcResult result = mvc.perform(get("/api/auth/me").header("X-Auth-Token", token)).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(result.getResponse().getContentType()).contains("application/json");

        // 4-5. El JSON contiene exactamente los campos autorizados, con los valores de este usuario
        String body = body(result);
        Map<String, Object> profile = json.readValue(body, Map.class);
        assertThat(profile.keySet()).containsExactlyInAnyOrderElementsOf(AUTHORIZED_FIELDS);
        assertThat(profile).containsEntry("id", USER_ID).containsEntry("email", EMAIL).containsEntry("name", NAME)
                .containsEntry("role", "CUSTOMER").containsEntry("active", true).containsEntry("authProvider", "LOCAL");

        // 6. No hay contraseñas ni nada confidencial, ni como campo ni dentro de ningún valor
        assertNoConfidentialData(body);
    }

    @Test
    void aGoogleAccountReportsItsProviderWithoutExposingAnythingElse() throws Exception {
        entity.authProvider = "GOOGLE";

        String body = body(mvc.perform(get("/api/auth/me").header("X-Auth-Token", token)).andReturn());

        assertThat(json.readValue(body, Map.class)).containsEntry("authProvider", "GOOGLE");
        assertThat(json.readValue(body, Map.class).keySet()).containsExactlyInAnyOrderElementsOf(AUTHORIZED_FIELDS);
        assertNoConfidentialData(body);
    }

    @Test
    void theTokenOfAnotherUserNeverReturnsThisProfile() throws Exception {
        String other = jwtUtil.generateToken("u-otro-secd01", "otro@ejemplo.test", "CUSTOMER");

        MvcResult result = mvc.perform(get("/api/auth/me").header("X-Auth-Token", other)).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(401);
        assertThat(body(result)).doesNotContain(EMAIL).doesNotContain(NAME);
    }

    // ---------------------------------------------------------------- ¿DTO o entidad?

    @Test
    void theControllerReturnsADtoNotTheDatabaseEntity() throws Exception {
        // El DTO declara solo los campos autorizados...
        assertThat(publicFieldNames(UserDTO.class)).containsExactlyInAnyOrderElementsOf(AUTHORIZED_FIELDS);
        // ...mientras que la entidad tiene además el hash de la contraseña. Lo único que la separa del cliente es el DTO.
        assertThat(fieldNames(User.class)).contains("password");
        assertThat(fieldNames(User.class)).containsAll(AUTHORIZED_FIELDS);
        assertThat(publicFieldNames(UserDTO.class)).doesNotContain("password");
    }

    @Test
    void controlIfTheEntityWereReturnedDirectlyTheHashWouldLeakSoTheDtoIsWhatProtects() throws Exception {
        // Prueba de la prueba: serializada tal cual, la entidad SÍ expone el hash. Si alguien cambiara el controlador para
        // devolver User en lugar de UserDTO, los otros tests de esta clase fallarían exactamente por esto.
        String leaked = json.writeValueAsString(entity);

        assertThat(leaked).contains("\"password\"").contains(PASSWORD_HASH);
    }

    // ---------------------------------------------------------------- las otras respuestas que traen el perfil

    @Test
    void updatingTheProfileReturnsTheSameMinimalDto() throws Exception {
        MvcResult result = mvc.perform(put("/api/auth/me").header("X-Auth-Token", token).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Nombre Ficticio Nuevo\"}")).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(json.readValue(body(result), Map.class).keySet()).containsExactlyInAnyOrderElementsOf(AUTHORIZED_FIELDS);
        assertNoConfidentialData(body(result));
    }

    @Test
    void loginReturnsTheSessionTokensAndAProfileWithTheSameMinimalFields() throws Exception {
        entity.password = new BCryptPasswordEncoder().encode(PASSWORD);

        MvcResult result = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + EMAIL + "\",\"password\":\"" + PASSWORD + "\"}")).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        Map<String, Object> session = json.readValue(body(result), Map.class);
        assertThat(session.keySet()).containsExactlyInAnyOrder("token", "refreshToken", "user");   // los tokens del login son lo esperado
        Map<String, Object> user = (Map<String, Object>) session.get("user");
        assertThat(user.keySet()).containsExactlyInAnyOrderElementsOf(AUTHORIZED_FIELDS);
        assertThat(json.writeValueAsString(user)).doesNotContain(PASSWORD).doesNotContain(entity.password).doesNotContain("\"password\"");
    }

    // ---------------------------------------------------------------- utilidades

    /** Ni la contraseña, ni su hash, ni palabras de un campo secreto, ni formas de token. */
    private void assertNoConfidentialData(String body) {
        assertThat(body).doesNotContain(PASSWORD).doesNotContain(PASSWORD_HASH).doesNotContain("$2a$").doesNotContain("$2b$");
        String lower = body.toLowerCase();
        for (String word : List.of("password", "contraseña", "hash", "secret", "token", "reset", "recover", "credential", "refresh", "salt")) {
            assertThat(lower).as("la respuesta no debe contener «%s»", word).doesNotContain(word);
        }
        assertThat(body).doesNotContainPattern("[A-Za-z0-9_-]{15,}\\.[A-Za-z0-9_-]{15,}\\.[A-Za-z0-9_-]{15,}");   // forma de JWT
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private static Set<String> publicFieldNames(Class<?> type) {
        Set<String> names = new TreeSet<>();
        Arrays.stream(type.getDeclaredFields()).filter(f -> Modifier.isPublic(f.getModifiers()) && !Modifier.isStatic(f.getModifiers()))
                .map(Field::getName).forEach(names::add);
        return names;
    }

    private static Set<String> fieldNames(Class<?> type) {
        Set<String> names = new TreeSet<>();
        Arrays.stream(type.getDeclaredFields()).filter(f -> !Modifier.isStatic(f.getModifiers())).map(Field::getName).forEach(names::add);
        return names;
    }
}
