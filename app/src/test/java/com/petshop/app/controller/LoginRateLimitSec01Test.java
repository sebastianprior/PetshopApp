package com.petshop.app.controller;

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
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * SEC-W01: límite de intentos de autenticación.
 *
 * DADO un usuario sin la cuenta bloqueada, CUANDO hace 5 intentos de login incorrectos dentro de 15 minutos, ENTONCES el
 * siguiente intento recibe HTTP 429 y la cuenta queda limitada durante 15 minutos.
 *
 * Usa el AuthController y el LoginRateLimiter reales (solo el repositorio de usuarios es simulado) y datos ficticios.
 * {@code LoginRateLimiter} toma la hora con {@code Instant.now()} y no tiene un reloj inyectable, así que para no esperar
 * 15 minutos reales el test corre hacia atrás las marcas de tiempo internas del limitador (ver {@link #rewind}).
 */
class LoginRateLimitSec01Test {

    private static final String JWT_SECRET = "test-secret-test-secret-test-secret-test-secret";
    private static final BCryptPasswordEncoder ENCODER = new BCryptPasswordEncoder();

    private static final String EMAIL = "usuario.prueba@ejemplo.test";
    private static final String OTHER_EMAIL = "otra.persona@ejemplo.test";
    private static final String UNKNOWN_EMAIL = "no.existe@ejemplo.test";
    private static final String RIGHT_PASSWORD = "Clave-Ficticia-123";
    private static final String WRONG_PASSWORD = "clave-equivocada";

    private UserRepository userRepository;
    private LoginRateLimiter limiter;
    private AuthController controller;

    @BeforeEach
    void setUp() {
        userRepository = mock(UserRepository.class);
        limiter = new LoginRateLimiter();
        controller = new AuthController(new JwtUtil(JWT_SECRET, 60_000), userRepository, mock(ResetTokenRepository.class),
                mock(NotificationService.class), limiter, mock(RefreshTokenService.class),
                new GoogleTokenVerifier("", keyId -> Optional.empty()));
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(new User("u-1", EMAIL, ENCODER.encode(RIGHT_PASSWORD), "Prueba")));
        when(userRepository.findByEmail(OTHER_EMAIL)).thenReturn(Optional.of(new User("u-2", OTHER_EMAIL, ENCODER.encode(RIGHT_PASSWORD), "Otra")));
    }

    // ---------------------------------------------------------------- criterio principal

    @Test
    void afterFiveWrongAttemptsTheSixthGets429EvenWithTheCorrectPassword() {
        for (int attempt = 1; attempt <= 5; attempt++) {
            assertThat(login(EMAIL, WRONG_PASSWORD).getStatusCode().value()).as("intento incorrecto %d", attempt).isEqualTo(401);
        }

        ResponseEntity<?> sixth = login(EMAIL, RIGHT_PASSWORD);

        assertThat(sixth.getStatusCode().value()).isEqualTo(429);
        assertThat(errorOf(sixth)).startsWith("Demasiados intentos fallidos");
    }

    @Test
    void theAccountStaysLimitedForFifteenMinutes() {
        failTimes(EMAIL, 5);

        long remaining = limiter.secondsLockedOut(EMAIL);

        // Recién bloqueada: faltan casi exactamente 15 minutos (900 s); se deja un margen de 10 s por el tiempo de ejecución
        assertThat(remaining).isBetween(890L, 900L);
        assertThat(errorOf(login(EMAIL, RIGHT_PASSWORD))).contains("15 minuto(s)");
    }

    @Test
    void keepsReturning429WhileLockedAndDoesNotExtendTheLock() {
        failTimes(EMAIL, 5);
        long before = limiter.secondsLockedOut(EMAIL);

        for (int i = 0; i < 3; i++) {
            assertThat(login(EMAIL, WRONG_PASSWORD).getStatusCode().value()).isEqualTo(429);
            assertThat(login(EMAIL, RIGHT_PASSWORD).getStatusCode().value()).isEqualTo(429);
        }

        assertThat(limiter.secondsLockedOut(EMAIL)).isLessThanOrEqualTo(before);
    }

    @Test
    void afterFifteenMinutesTheAccountCanLoginAgain() {
        failTimes(EMAIL, 5);
        assertThat(login(EMAIL, RIGHT_PASSWORD).getStatusCode().value()).isEqualTo(429);

        rewind(EMAIL, Duration.ofMinutes(15).plusSeconds(1));

        assertThat(limiter.secondsLockedOut(EMAIL)).isZero();
        assertThat(login(EMAIL, RIGHT_PASSWORD).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void afterTheLockExpiresTheCounterStartsOverNeedingFiveNewFailures() {
        failTimes(EMAIL, 5);
        rewind(EMAIL, Duration.ofMinutes(15).plusSeconds(1));

        failTimes(EMAIL, 4);
        assertThat(login(EMAIL, WRONG_PASSWORD).getStatusCode().value()).as("quinto fallo de la ventana nueva").isEqualTo(401);
        assertThat(login(EMAIL, RIGHT_PASSWORD).getStatusCode().value()).as("sexto intento").isEqualTo(429);
    }

    // ---------------------------------------------------------------- bordes de la regla

    @Test
    void fourWrongAttemptsDoNotLockTheAccount() {
        failTimes(EMAIL, 4);

        assertThat(login(EMAIL, RIGHT_PASSWORD).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void theFifthWrongAttemptStillAnswers401AndTheLockStartsAfterIt() {
        failTimes(EMAIL, 4);

        assertThat(login(EMAIL, WRONG_PASSWORD).getStatusCode().value()).isEqualTo(401);
        assertThat(limiter.secondsLockedOut(EMAIL)).isPositive();
    }

    @Test
    void failuresOlderThanFifteenMinutesDoNotCount() {
        failTimes(EMAIL, 4);
        rewind(EMAIL, Duration.ofMinutes(15).plusSeconds(1));

        // El quinto fallo cae en una ventana nueva: cuenta como el primero y no bloquea
        assertThat(login(EMAIL, WRONG_PASSWORD).getStatusCode().value()).isEqualTo(401);
        assertThat(login(EMAIL, RIGHT_PASSWORD).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void aSuccessfulLoginResetsTheCounter() {
        failTimes(EMAIL, 4);
        assertThat(login(EMAIL, RIGHT_PASSWORD).getStatusCode().value()).isEqualTo(200);

        failTimes(EMAIL, 4);

        assertThat(login(EMAIL, RIGHT_PASSWORD).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void theLockIsPerAccountAndDoesNotAffectOtherUsers() {
        failTimes(EMAIL, 5);

        assertThat(login(EMAIL, RIGHT_PASSWORD).getStatusCode().value()).isEqualTo(429);
        assertThat(login(OTHER_EMAIL, RIGHT_PASSWORD).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void emailCaseAndSpacesDoNotAllowEscapingTheLimit() {
        failTimes(EMAIL, 5);

        assertThat(login("  " + EMAIL.toUpperCase() + " ", RIGHT_PASSWORD).getStatusCode().value()).isEqualTo(429);
    }

    // ---------------------------------------------------------------- los mensajes no revelan si el usuario existe

    @Test
    void wrongPasswordAndUnknownUserGetExactlyTheSame401() {
        ResponseEntity<?> existing = login(EMAIL, WRONG_PASSWORD);
        ResponseEntity<?> unknown = login(UNKNOWN_EMAIL, WRONG_PASSWORD);

        assertThat(existing.getStatusCode()).isEqualTo(unknown.getStatusCode());
        assertThat(existing.getBody()).isEqualTo(unknown.getBody());
        assertThat(errorOf(unknown)).isEqualTo("Credenciales inválidas");
    }

    @Test
    void anUnknownEmailIsLimitedTooSoTheLockDoesNotRevealWhetherTheUserExists() {
        failTimes(UNKNOWN_EMAIL, 5);
        failTimes(EMAIL, 5);

        ResponseEntity<?> unknown = login(UNKNOWN_EMAIL, WRONG_PASSWORD);
        ResponseEntity<?> existing = login(EMAIL, WRONG_PASSWORD);

        assertThat(unknown.getStatusCode().value()).isEqualTo(429);
        assertThat(existing.getStatusCode().value()).isEqualTo(429);
        assertThat(unknown.getBody()).isEqualTo(existing.getBody());
    }

    /**
     * HALLAZGO SEC-W01-H1 (documenta el comportamiento ACTUAL, no el deseado): el controlador revisa si la cuenta está
     * deshabilitada ANTES de comprobar la contraseña, así que quien conozca un email puede saber que existe y que fue
     * deshabilitada sin tener su contraseña (403 distinto del 401 genérico). Si se corrige, este test debe cambiarse para
     * exigir la misma respuesta que un usuario inexistente.
     */
    @Test
    void currentBehaviorADisabledAccountAnswersDifferentlyFromAnUnknownUser() {
        User disabled = new User("u-3", "deshabilitada@ejemplo.test", ENCODER.encode(RIGHT_PASSWORD), "Baja");
        disabled.active = false;
        when(userRepository.findByEmail("deshabilitada@ejemplo.test")).thenReturn(Optional.of(disabled));

        ResponseEntity<?> response = login("deshabilitada@ejemplo.test", WRONG_PASSWORD);

        assertThat(response.getStatusCode().value()).isEqualTo(403);
        assertThat(errorOf(response)).contains("deshabilitada");
    }

    // ---------------------------------------------------------------- utilidades

    private ResponseEntity<?> login(String email, String password) {
        return controller.login(Map.of("email", email, "password", password));
    }

    private void failTimes(String email, int times) {
        for (int i = 0; i < times; i++) {
            login(email, WRONG_PASSWORD);
        }
    }

    private static String errorOf(ResponseEntity<?> response) {
        return String.valueOf(((Map<?, ?>) response.getBody()).get("error"));
    }

    /**
     * Simula que pasó tiempo corriendo hacia atrás el inicio de la ventana y el fin del bloqueo de ese email. Es lo único
     * que se toca por reflexión: la lógica probada (contar, bloquear, responder 429) es la real.
     */
    @SuppressWarnings("unchecked")
    private void rewind(String email, Duration time) {
        try {
            Field attemptsField = LoginRateLimiter.class.getDeclaredField("attempts");
            attemptsField.setAccessible(true);
            Object attempt = ((ConcurrentHashMap<String, Object>) attemptsField.get(limiter)).get(email.trim().toLowerCase());
            assertThat(attempt).as("el limitador debe tener registro de %s", email).isNotNull();
            for (String name : new String[] {"windowStart", "lockedUntil"}) {
                Field field = attempt.getClass().getDeclaredField(name);
                field.setAccessible(true);
                Instant value = (Instant) field.get(attempt);
                if (value != null) {
                    field.set(attempt, value.minus(time));
                }
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("No se pudo adelantar el reloj del limitador", e);
        }
    }
}
