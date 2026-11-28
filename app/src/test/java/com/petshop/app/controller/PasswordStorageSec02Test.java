package com.petshop.app.controller;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.petshop.app.dto.RegisterRequest;
import com.petshop.app.model.User;
import com.petshop.app.repository.ResetTokenRepository;
import com.petshop.app.repository.UserRepository;
import com.petshop.app.service.GoogleTokenVerifier;
import com.petshop.app.service.JwtUtil;
import com.petshop.app.service.LoginRateLimiter;
import com.petshop.app.service.NotificationService;
import com.petshop.app.service.RefreshTokenService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * SEC-W02: almacenamiento seguro de contraseñas.
 *
 * DADO un usuario ficticio que se registra con una contraseña válida, CUANDO el sistema almacena sus credenciales,
 * ENTONCES la contraseña queda protegida con bcrypt con sal, nunca en texto plano ni en los logs.
 *
 * Entorno aislado: el AuthController es el real y el repositorio de usuarios es uno en memoria (un mapa) que guarda
 * exactamente lo que el controlador le entrega a {@code save()}, que es lo que Hibernate escribe sin cambios en la columna
 * {@code users.password} (la entidad {@link User} no tiene conversores). No toca ninguna base real. Las contraseñas son
 * ficticias y de un solo uso.
 */
class PasswordStorageSec02Test {

    private static final String JWT_SECRET = "test-secret-test-secret-test-secret-test-secret";
    /** Formato de un hash bcrypt: $2a$ + costo + 22 caracteres de sal + 31 de hash = 60 caracteres. */
    private static final Pattern BCRYPT_FORMAT = Pattern.compile("^\\$2[aby]\\$\\d{2}\\$[./A-Za-z0-9]{53}$");

    // Contraseñas ficticias, con una marca fácil de buscar en los logs
    private static final String PASSWORD = "Ficticia-SEC02-Alfa-7731";
    private static final String NEW_PASSWORD = "Ficticia-SEC02-Beta-9042";

    private final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder();
    private final Map<String, User> database = new ConcurrentHashMap<>();   // "tabla users" en memoria, por email
    private final Map<String, User> byId = new ConcurrentHashMap<>();

    private AuthController controller;
    private JwtUtil jwtUtil;
    private ListAppender<ILoggingEvent> logs;
    private Logger rootLogger;
    private Level originalLevel;

    @BeforeEach
    void setUp() {
        UserRepository users = mock(UserRepository.class);
        when(users.save(any(User.class))).thenAnswer(invocation -> {
            User saved = invocation.getArgument(0);
            database.put(saved.email, saved);
            byId.put(saved.id, saved);
            return saved;
        });
        when(users.findByEmail(anyString())).thenAnswer(invocation -> Optional.ofNullable(database.get((String) invocation.getArgument(0))));
        when(users.findById(anyString())).thenAnswer(invocation -> Optional.ofNullable(byId.get((String) invocation.getArgument(0))));

        jwtUtil = new JwtUtil(JWT_SECRET, 60_000);
        RefreshTokenService refreshTokens = mock(RefreshTokenService.class);
        when(refreshTokens.issue(anyString())).thenReturn("refresh-ficticio");
        controller = new AuthController(jwtUtil, users, mock(ResetTokenRepository.class), mock(NotificationService.class),
                new LoginRateLimiter(), refreshTokens, new GoogleTokenVerifier("", keyId -> Optional.empty()));

        // Captura TODO lo que se escribe en los logs mientras corre el test, en cualquier nivel
        rootLogger = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        originalLevel = rootLogger.getLevel();
        rootLogger.setLevel(Level.ALL);
        logs = new ListAppender<>();
        logs.start();
        rootLogger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        rootLogger.detachAppender(logs);
        rootLogger.setLevel(originalLevel);
    }

    // ---------------------------------------------------------------- lo que se guarda

    @Test
    void theStoredPasswordIsDifferentFromTheOriginalAndIsABcryptHash() {
        register("ana@ejemplo.test", PASSWORD);

        String stored = database.get("ana@ejemplo.test").password;

        assertThat(stored).isNotEqualTo(PASSWORD);
        assertThat(stored).doesNotContain(PASSWORD);
        assertThat(stored).matches(BCRYPT_FORMAT);
    }

    @Test
    void bcryptVerifiesTheCorrectPasswordAndRejectsAnyOther() {
        register("ana@ejemplo.test", PASSWORD);

        String stored = database.get("ana@ejemplo.test").password;

        assertThat(bcrypt.matches(PASSWORD, stored)).isTrue();
        assertThat(bcrypt.matches(PASSWORD + "x", stored)).isFalse();
        assertThat(bcrypt.matches(PASSWORD.toLowerCase(), stored)).isFalse();
        assertThat(bcrypt.matches("", stored)).isFalse();
    }

    @Test
    void twoUsersWithTheSamePasswordGetDifferentHashesBecauseOfTheSalt() {
        register("ana@ejemplo.test", PASSWORD);
        register("beto@ejemplo.test", PASSWORD);

        String hashAna = database.get("ana@ejemplo.test").password;
        String hashBeto = database.get("beto@ejemplo.test").password;

        assertThat(hashAna).isNotEqualTo(hashBeto);
        // La sal son los 22 caracteres que siguen a "$2a$10$": tiene que ser distinta en cada usuario
        assertThat(saltOf(hashAna)).hasSize(22).isNotEqualTo(saltOf(hashBeto));
        // ...y aun así los dos verifican con la misma contraseña
        assertThat(bcrypt.matches(PASSWORD, hashAna)).isTrue();
        assertThat(bcrypt.matches(PASSWORD, hashBeto)).isTrue();
    }

    @Test
    void theCostFactorIsAtLeastTen() {
        register("ana@ejemplo.test", PASSWORD);

        int cost = Integer.parseInt(database.get("ana@ejemplo.test").password.substring(4, 6));

        assertThat(cost).isGreaterThanOrEqualTo(10);
    }

    @Test
    void theRegisterResponseNeverCarriesThePasswordNorTheHash() {
        ResponseEntity<?> response = register("ana@ejemplo.test", PASSWORD);

        String body = String.valueOf(response.getBody());
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(body).doesNotContain(PASSWORD).doesNotContain(database.get("ana@ejemplo.test").password);
    }

    // ---------------------------------------------------------------- otros caminos que escriben una contraseña

    @Test
    void changingThePasswordStoresAnewHashAndNeverThePlainText() {
        register("ana@ejemplo.test", PASSWORD);
        User ana = database.get("ana@ejemplo.test");
        String oldHash = ana.password;
        String token = jwtUtil.generateToken(ana.id, ana.email, "CUSTOMER");

        ResponseEntity<?> response = controller.changePassword(token, Map.of("currentPassword", PASSWORD, "newPassword", NEW_PASSWORD));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(ana.password).isNotEqualTo(oldHash).isNotEqualTo(NEW_PASSWORD).matches(BCRYPT_FORMAT);
        assertThat(bcrypt.matches(NEW_PASSWORD, ana.password)).isTrue();
        assertThat(bcrypt.matches(PASSWORD, ana.password)).isFalse();
    }

    // ---------------------------------------------------------------- los logs

    @Test
    void theOriginalPasswordNeverAppearsInTheLogsAcrossAllTheFlows() {
        register("ana@ejemplo.test", PASSWORD);                                   // alta
        controller.login(Map.of("email", "ana@ejemplo.test", "password", PASSWORD));          // ingreso correcto
        controller.login(Map.of("email", "ana@ejemplo.test", "password", NEW_PASSWORD));      // ingreso fallido
        controller.login(Map.of("email", "nadie@ejemplo.test", "password", NEW_PASSWORD));    // usuario inexistente
        register("ana@ejemplo.test", PASSWORD);                                   // alta duplicada (409)
        register("flojo@ejemplo.test", "12345");                                  // contraseña que no cumple la política
        User ana = database.get("ana@ejemplo.test");
        String token = jwtUtil.generateToken(ana.id, ana.email, "CUSTOMER");
        controller.changePassword(token, Map.of("currentPassword", PASSWORD, "newPassword", NEW_PASSWORD));  // cambio

        List<String> everythingLogged = everythingLogged();

        // Que "no aparece" tenga valor lo demuestra theLogCaptureReallyWorks: el mismo captor sí ve una contraseña registrada a propósito
        assertThat(everythingLogged).noneMatch(line -> line.contains(PASSWORD));
        assertThat(everythingLogged).noneMatch(line -> line.contains(NEW_PASSWORD));
        assertThat(everythingLogged).noneMatch(line -> line.contains(ana.password));
    }

    @Test
    void theLogCaptureReallyWorks() {
        // Prueba de la prueba: si alguien registrara la contraseña, el captor la vería
        org.slf4j.LoggerFactory.getLogger("sec02.canario").warn("canario {}", PASSWORD);

        assertThat(everythingLogged()).anyMatch(line -> line.contains(PASSWORD));
    }

    // ---------------------------------------------------------------- utilidades

    private ResponseEntity<?> register(String email, String password) {
        RegisterRequest request = new RegisterRequest();
        request.email = email;
        request.password = password;
        request.name = "Persona de Prueba";
        return controller.register(request);
    }

    /** Mensaje con argumentos ya aplicados, argumentos sueltos, MDC y texto de las excepciones de cada línea de log. */
    private List<String> everythingLogged() {
        List<String> lines = new ArrayList<>();
        for (ILoggingEvent event : new ArrayList<>(logs.list)) {
            lines.add(String.valueOf(event.getFormattedMessage()));
            lines.add(String.valueOf(event.getMessage()));
            if (event.getArgumentArray() != null) {
                for (Object argument : event.getArgumentArray()) {
                    lines.add(String.valueOf(argument));
                }
            }
            lines.add(String.valueOf(event.getMDCPropertyMap()));
            for (IThrowableProxy t = event.getThrowableProxy(); t != null; t = t.getCause()) {
                lines.add(t.getClassName() + ": " + t.getMessage());
            }
        }
        return lines;
    }

    private static String saltOf(String bcryptHash) {
        return bcryptHash.substring(7, 29);
    }
}
