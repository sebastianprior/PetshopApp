package com.petshop.app.controller;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.petshop.app.model.RefreshToken;
import com.petshop.app.model.ResetToken;
import com.petshop.app.model.User;
import com.petshop.app.repository.RefreshTokenRepository;
import com.petshop.app.repository.ResetTokenRepository;
import com.petshop.app.repository.UserRepository;
import com.petshop.app.service.GoogleTokenVerifier;
import com.petshop.app.service.JwtUtil;
import com.petshop.app.service.LogNotificationService;
import com.petshop.app.service.LoginRateLimiter;
import com.petshop.app.service.RefreshTokenService;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyIterable;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * SEC-D02: protección de información confidencial en los logs.
 *
 * DADO un usuario ficticio que realiza operaciones de autenticación, CUANDO el sistema genera registros durante el login, el
 * refresh, el logout o el rechazo de una autenticación, ENTONCES los logs no contienen contraseñas en texto plano, access
 * tokens completos, refresh tokens completos ni claves secretas.
 *
 * Se ejecuta un recorrido completo con el AuthController, el JwtUtil, el RefreshTokenService y el LogNotificationService
 * reales detrás de MockMvc (repositorios en memoria). Todas las credenciales son ficticias y llevan una marca reconocible.
 * Se capturan TODOS los logs de la JVM (de cualquier librería y en cualquier nivel, también DEBUG y TRACE, que es lo peor que
 * podría llegar a activarse) y se busca cada secreto: el valor completo y también fragmentos de 20 caracteres de los tokens.
 * Si algo se filtrara, el mensaje del test mostraría solo la clase de dato y la posición, nunca su contenido.
 */
class AuthLogsSecD02Test {

    // Credenciales ficticias reconocibles (cada una aparece en los logs solo si hay una fuga)
    private static final String JWT_SECRET = "clave-ficticia-secd02-solo-para-tests-0123456789";
    private static final String PASSWORD_OK = "Ficticia-SECD02-Correcta-4417";
    private static final String PASSWORD_BAD = "Ficticia-SECD02-Equivocada-9013";
    private static final String PASSWORD_CHANGED = "Ficticia-SECD02-Cambiada-7720";
    private static final String PASSWORD_NEW = "Ficticia-SECD02-Nueva-3358";
    private static final String PASSWORD_IN_BROKEN_BODY = "Ficticia-SECD02-CuerpoRoto-5561";
    private static final String PASSWORD_TOO_LONG = "ñ".repeat(40) + "-SECD02";   // supera los 72 bytes de bcrypt
    private static final String GOOGLE_CREDENTIAL = "eyJmYWtl.marca-secd02-credencial-de-google-0001.firma-falsa-secd02-0001";

    private static final String EMAIL = "auth.logs.ficticio@ejemplo.test";
    private static final String OTHER_EMAIL = "bloqueado.ficticio@ejemplo.test";

    private static final Pattern JWT_SHAPE = Pattern.compile("[A-Za-z0-9_-]{15,}\\.[A-Za-z0-9_-]{15,}\\.[A-Za-z0-9_-]{15,}");

    @TempDir
    Path mailbox;

    private final JsonMapper json = JsonMapper.builder().build();
    private final Map<String, User> users = new ConcurrentHashMap<>();
    private final Map<String, User> usersById = new ConcurrentHashMap<>();
    private final Map<String, RefreshToken> refreshTable = new ConcurrentHashMap<>();
    private final Map<String, ResetToken> resetTable = new ConcurrentHashMap<>();
    /** Secretos completos que no deben aparecer; se completa a medida que el recorrido los genera. */
    private final Set<String> secrets = new LinkedHashSet<>();
    /** Tokens: además del valor completo se buscan fragmentos de 20 caracteres de su parte variable. */
    private final Set<String> tokens = new LinkedHashSet<>();

    private MockMvc mvc;
    private JwtUtil jwtUtil;
    private ListAppender<ILoggingEvent> logs;
    private Logger rootLogger;
    private Level originalLevel;
    private final List<String> thrownMessages = new ArrayList<>();
    private final List<Session> issuedSessions = new ArrayList<>();

    @BeforeEach
    void setUp() {
        UserRepository userRepository = mock(UserRepository.class);
        when(userRepository.save(any(User.class))).thenAnswer(inv -> {
            User saved = inv.getArgument(0);
            users.put(saved.email, saved);
            usersById.put(saved.id, saved);
            return saved;
        });
        when(userRepository.findByEmail(anyString())).thenAnswer(inv -> Optional.ofNullable(users.get((String) inv.getArgument(0))));
        when(userRepository.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(usersById.get((String) inv.getArgument(0))));

        RefreshTokenRepository refreshRepository = mock(RefreshTokenRepository.class);
        when(refreshRepository.save(any(RefreshToken.class))).thenAnswer(inv -> {
            RefreshToken token = inv.getArgument(0);
            refreshTable.put(token.tokenHash, token);
            return token;
        });
        when(refreshRepository.saveAll(anyIterable())).thenAnswer(inv -> {
            Iterable<RefreshToken> all = inv.getArgument(0);
            all.forEach(token -> refreshTable.put(token.tokenHash, token));
            return all;
        });
        when(refreshRepository.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(refreshTable.get((String) inv.getArgument(0))));
        when(refreshRepository.findByUserId(anyString())).thenAnswer(inv ->
                new ArrayList<>(refreshTable.values().stream().filter(t -> t.userId.equals(inv.getArgument(0))).toList()));

        ResetTokenRepository resetRepository = mock(ResetTokenRepository.class);
        when(resetRepository.save(any(ResetToken.class))).thenAnswer(inv -> {
            ResetToken token = inv.getArgument(0);
            resetTable.put(token.token, token);
            return token;
        });
        when(resetRepository.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(resetTable.get((String) inv.getArgument(0))));
        org.mockito.Mockito.doAnswer(inv -> {
            resetTable.remove(((ResetToken) inv.getArgument(0)).token);
            return null;
        }).when(resetRepository).delete(any(ResetToken.class));

        jwtUtil = new JwtUtil(JWT_SECRET, 60_000);
        AuthController controller = new AuthController(jwtUtil, userRepository, resetRepository, new LogNotificationService(mailbox.toString()),
                new LoginRateLimiter(), new RefreshTokenService(refreshRepository, 604_800_000L),
                new GoogleTokenVerifier("client-ficticio-secd02", keyId -> Optional.empty()));
        mvc = MockMvcBuilders.standaloneSetup(controller).build();

        secrets.addAll(List.of(JWT_SECRET, PASSWORD_OK, PASSWORD_BAD, PASSWORD_CHANGED, PASSWORD_NEW, PASSWORD_IN_BROKEN_BODY, PASSWORD_TOO_LONG, GOOGLE_CREDENTIAL));

        // Captura todo lo que se escribe en los logs de la JVM; cada test fija el nivel con captureAt(...)
        rootLogger = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        originalLevel = rootLogger.getLevel();
        logs = new ListAppender<>();
        logs.start();
        rootLogger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        rootLogger.detachAppender(logs);
        rootLogger.setLevel(originalLevel);
    }

    // ---------------------------------------------------------------- el criterio

    /** Recorrido de autenticación con operaciones válidas e inválidas (alta, ingreso, refresh, logout, rechazos, recuperación, bloqueo, errores). */
    private void runJourney() throws Exception {
        // ---- Alta, ingreso correcto e ingresos rechazados
        send("/api/auth/register", "{\"email\":\"" + EMAIL + "\",\"password\":\"" + PASSWORD_OK + "\",\"name\":\"Persona Ficticia\"}", 200);
        Session first = login(EMAIL, PASSWORD_OK);
        send("/api/auth/login", credentials(EMAIL, PASSWORD_BAD), 401);                 // contraseña incorrecta
        send("/api/auth/login", credentials("nadie@ejemplo.test", PASSWORD_BAD), 401); // usuario inexistente

        // ---- Refresh válido y uso del access token
        Session second = refresh(first.refreshToken);
        assertThat(fetch("/api/auth/me", second.accessToken, 200)).isNotBlank();

        // ---- Rechazo de tokens: alterado, firmado por otro emisor, vencido y basura
        String tampered = tamperRole(second.accessToken);
        String foreign = Jwts.builder().subject("u-impostor").claim("marca", "secd02-token-ajeno").issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(Keys.hmacShaKeyFor("otra-clave-ficticia-secd02-solo-tests-9876543210".getBytes(StandardCharsets.UTF_8))).compact();
        String expired = Jwts.builder().subject(first.userId).issuedAt(new Date(System.currentTimeMillis() - 7_200_000))
                .expiration(new Date(System.currentTimeMillis() - 3_600_000)).signWith(Keys.hmacShaKeyFor(JWT_SECRET.getBytes(StandardCharsets.UTF_8))).compact();
        for (String rejected : List.of(tampered, foreign, expired, "token-basura-secd02-sin-forma-de-jwt")) {
            tokens.add(rejected);
            fetch("/api/auth/me", rejected, 401);
        }

        // ---- Logout, reutilización del refresh token revocado (cierra las sesiones) y refresh con un token desconocido
        send("/api/auth/logout", "{\"refreshToken\":\"" + second.refreshToken + "\"}", 200);
        send("/api/auth/refresh", "{\"refreshToken\":\"" + second.refreshToken + "\"}", 401);
        send("/api/auth/refresh", "{\"refreshToken\":\"refresh-desconocido-secd02-0000000000000000\"}", 401);
        tokens.add("refresh-desconocido-secd02-0000000000000000");

        // ---- Cambio de contraseña con la sesión nueva
        Session third = login(EMAIL, PASSWORD_OK);
        send("/api/auth/change-password", "{\"currentPassword\":\"" + PASSWORD_OK + "\",\"newPassword\":\"" + PASSWORD_CHANGED + "\"}", 200, third.accessToken);
        send("/api/auth/change-password", "{\"currentPassword\":\"" + PASSWORD_BAD + "\",\"newPassword\":\"" + PASSWORD_NEW + "\"}", 401, third.accessToken);

        // ---- Recuperación: el token llega por la casilla simulada (no por los logs) y se usa para restablecer
        send("/api/auth/recover", "{\"email\":\"" + EMAIL + "\"}", 200);
        String resetToken = resetTokenFromMailbox();
        tokens.add(resetToken);
        send("/api/auth/reset", "{\"token\":\"" + resetToken + "\",\"password\":\"" + PASSWORD_NEW + "\"}", 200);
        send("/api/auth/reset", "{\"token\":\"" + resetToken + "\",\"password\":\"" + PASSWORD_NEW + "\"}", 400);   // token ya usado
        Session fourth = login(EMAIL, PASSWORD_NEW);

        // ---- Bloqueo por intentos fallidos (429)
        send("/api/auth/register", "{\"email\":\"" + OTHER_EMAIL + "\",\"password\":\"" + PASSWORD_OK + "\",\"name\":\"Otra Persona\"}", 200);
        for (int i = 0; i < 5; i++) {
            send("/api/auth/login", credentials(OTHER_EMAIL, PASSWORD_BAD), 401);
        }
        send("/api/auth/login", credentials(OTHER_EMAIL, PASSWORD_OK), 429);

        // ---- Cuerpos mal formados que contienen una contraseña (Spring registra estos errores de lectura)
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + EMAIL + "\",\"password\":\"" + PASSWORD_IN_BROKEN_BODY));
        mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + EMAIL + "\",\"password\":\"" + PASSWORD_IN_BROKEN_BODY + "\",,}"));

        // ---- Ingreso con Google con una credencial inválida
        send("/api/auth/google", "{\"credential\":\"" + GOOGLE_CREDENTIAL + "\"}", 401);

        // ---- Un error inesperado: contraseña más larga de lo que admite bcrypt (el servidor no debe registrarla ni devolverla)
        try {
            mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"email\":\"largo@ejemplo.test\",\"password\":\"" + PASSWORD_TOO_LONG + "\",\"name\":\"Largo\"}"));
        } catch (Exception e) {
            for (Throwable t = e; t != null; t = t.getCause()) {
                thrownMessages.add(String.valueOf(t.getMessage()));
            }
        }

        issuedSessions.addAll(List.of(first, second, third, fourth));
    }

    /** Todos los tokens emitidos durante el recorrido y los hashes guardados son secretos que no deben aparecer en los logs. */
    private void registerIssuedSecrets() {
        for (Session session : issuedSessions) {
            tokens.add(session.accessToken);
            tokens.add(session.refreshToken);
        }
        secrets.addAll(tokens);
        users.values().forEach(user -> secrets.add(user.password));   // los hashes bcrypt guardados
    }

    private void verifyNothingConfidentialWasLogged() {
        List<String> logged = everythingLogged();
        assertThat(logged).as("el captor recibió registros de la JVM").isNotEmpty();
        assertNoSecretIsLogged(logged);
        assertNoSecretIsLogged(thrownMessages);   // ni en el texto de las excepciones que sube el servidor
    }

    /** Nivel de logging que la aplicación publicada usa de verdad: el de la raíz en logback-spring.xml. */
    private static Level shippedRootLevel() {
        try (java.io.InputStream in = AuthLogsSecD02Test.class.getResourceAsStream("/logback-spring.xml")) {
            Matcher matcher = Pattern.compile("<root +level=[\"']([A-Za-z]+)[\"']").matcher(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            assertThat(matcher.find()).as("logback-spring.xml debe declarar el nivel de la raíz").isTrue();
            return Level.valueOf(matcher.group(1));
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
    }

    // ---- A. Como está configurada la aplicación (lo que se escribe en producción)

    @Test
    void noSecretAppearsInTheLogsAtTheLevelTheApplicationIsConfiguredWith() throws Exception {
        rootLogger.setLevel(shippedRootLevel());

        runJourney();
        registerIssuedSecrets();

        verifyNothingConfidentialWasLogged();
        writeEvidence();
    }

    // ---- B y C. Si alguien activa DEBUG o TRACE: el código de PetshopApp sigue sin escribir secretos; el framework sí

    /**
     * HALLAZGO SEC-D02-H1 (documenta el comportamiento ACTUAL del framework, no de la aplicación): con el nivel DEBUG, Spring MVC
     * escribe el comienzo (100 caracteres) de cada cuerpo que recibe y de cada respuesta que envía, donde viajan las contraseñas
     * del login y los tokens del login y del refresh, y con TRACE escribe los cuerpos completos y los argumentos de cada llamada
     * (el header X-Auth-Token). La
     * aplicación publicada usa INFO y ningún logger está subido (ver el test de configuración), así que hoy no ocurre; esto deja
     * constancia de por qué NO se debe activar DEBUG ni TRACE en un entorno real. Lo que sí es responsabilidad del proyecto, y
     * se verifica acá, es que ningún logger com.petshop escriba un secreto en ningún nivel.
     */
    @Test
    void currentBehaviorWithDebugEnabledOnlySpringItselfWritesTruncatedBodiesAndTheApplicationCodeWritesNothing() throws Exception {
        rootLogger.setLevel(Level.DEBUG);

        runJourney();
        registerIssuedSecrets();

        Set<String> loggers = loggersThatWroteSecrets();
        assertThat(loggers).as("con DEBUG Spring escribe parte de los cuerpos (solo se muestran nombres de logger)").isNotEmpty();
        assertThat(loggers).as("ningún logger de la aplicación escribe secretos").noneMatch(name -> name.startsWith("com.petshop"));
        assertThat(loggers).allMatch(name -> name.startsWith("org.springframework."));
        // ...y como trunca a 100 caracteres, un cuerpo de login corto (email y contraseña) queda escrito entero
        assertThat(findLeaks(everythingLogged())).anyMatch(leak -> leak.startsWith("contraseña/secreto completo"));
    }

    @Test
    void currentBehaviorWithTraceEnabledSpringItselfWritesRequestArgumentsAndBodiesButTheApplicationCodeStillWritesNothing() throws Exception {
        rootLogger.setLevel(Level.TRACE);

        runJourney();
        registerIssuedSecrets();

        assertThat(findLeaks(everythingLogged())).as("con TRACE sí hay datos confidenciales (se muestra solo la clase de dato)").isNotEmpty();
        Set<String> loggers = loggersThatWroteSecrets();
        assertThat(loggers).as("quien lo escribe es Spring, no el código de la aplicación").isNotEmpty()
                .noneMatch(name -> name.startsWith("com.petshop")).allMatch(name -> name.startsWith("org.springframework."));
    }

    /** Nombres de los loggers que escribieron algún secreto o fragmento de token (nunca el contenido). */
    private Set<String> loggersThatWroteSecrets() {
        Set<String> loggers = new LinkedHashSet<>();
        for (ILoggingEvent event : new ArrayList<>(logs.list)) {
            String text = event.getFormattedMessage() + " " + java.util.Arrays.toString(event.getArgumentArray());
            if (!findLeaks(List.of(text)).isEmpty()) {
                loggers.add(event.getLoggerName());
            }
        }
        return loggers;
    }

    @Test
    void theShippedLoggingConfigurationIsInfoAndNoLoggerIsRaisedToDebugOrTrace() throws Exception {
        assertThat(shippedRootLevel()).isEqualTo(Level.INFO);

        String logback;
        try (java.io.InputStream in = getClass().getResourceAsStream("/logback-spring.xml")) {
            logback = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertThat(logback).doesNotContainPattern("level=\"(?i:debug|trace|all)\"");
        assertThat(logback).doesNotContainIgnoringCase("<logger");

        java.util.Properties properties = new java.util.Properties();
        try (java.io.InputStream in = getClass().getResourceAsStream("/application.properties")) {
            properties.load(in);
        }
        assertThat(properties.stringPropertyNames()).noneMatch(name -> name.startsWith("logging.level"));
        assertThat(properties.getProperty("spring.mvc.log-request-details", "false")).isEqualToIgnoringCase("false");
        assertThat(properties.getProperty("spring.jpa.show-sql", "false")).isEqualToIgnoringCase("false");
    }

    @Test
    void theLogCaptureReallyWorksSoAbsenceIsMeaningful() {
        // Prueba de la prueba: si alguien registrara un secreto (completo o parcial), este mismo detector lo encontraría
        String token = jwtUtil.generateToken("u-canario", "canario@ejemplo.test", "CUSTOMER");
        tokens.add(token);
        secrets.add(PASSWORD_OK);

        LoggerFactory.getLogger("sec-d02.canario").warn("canario completo {}", PASSWORD_OK);
        assertThat(findLeaks(everythingLogged())).anyMatch(leak -> leak.startsWith("contraseña/secreto completo"));

        logs.list.clear();
        LoggerFactory.getLogger("sec-d02.canario").warn("canario parcial {}", token.substring(token.indexOf('.') + 5, token.indexOf('.') + 45));
        assertThat(findLeaks(everythingLogged())).anyMatch(leak -> leak.startsWith("fragmento de token"));
    }

    @Test
    void theLoggedErrorsOfTheRejectionsDoNotDescribeSecrets() throws Exception {
        rootLogger.setLevel(shippedRootLevel());
        String foreign = Jwts.builder().subject("u-impostor").claim("marca", "secd02-token-ajeno").issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(Keys.hmacShaKeyFor("otra-clave-ficticia-secd02-solo-tests-9876543210".getBytes(StandardCharsets.UTF_8))).compact();
        tokens.add(foreign);
        secrets.addAll(tokens);

        fetch("/api/auth/me", foreign, 401);
        send("/api/auth/google", "{\"credential\":\"" + GOOGLE_CREDENTIAL + "\"}", 401);
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"x@ejemplo.test\",\"password\":\"" + PASSWORD_IN_BROKEN_BODY));

        List<String> errorsAndWarnings = logs.list.stream().filter(e -> e.getLevel().isGreaterOrEqual(Level.WARN)).map(ILoggingEvent::getFormattedMessage).toList();
        assertNoSecretIsLogged(errorsAndWarnings);
        assertNoSecretIsLogged(everythingLogged());
    }

    // ---------------------------------------------------------------- utilidades de detección

    private void assertNoSecretIsLogged(List<String> lines) {
        // Solo se informa la clase de dato y la posición del renglón; jamás el contenido encontrado
        assertThat(findLeaks(lines)).as("filtraciones de datos confidenciales en los logs (se muestra solo la clase de dato, enmascarada)").isEmpty();
    }

    private List<String> findLeaks(List<String> lines) {
        List<String> leaks = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            for (String secret : secrets) {
                if (!secret.isBlank() && line.contains(secret)) {
                    leaks.add("contraseña/secreto completo (" + secret.length() + " caracteres, empieza con «" + secret.substring(0, Math.min(3, secret.length())) + "***») en el renglón " + i);
                }
            }
            for (String token : tokens) {
                String variable = token.contains(".") ? token.substring(token.indexOf('.') + 1) : token;   // sin el encabezado, que es común a todos los JWT
                for (int start = 0; start + 20 <= variable.length(); start += 5) {
                    if (line.contains(variable.substring(start, start + 20))) {
                        leaks.add("fragmento de token (" + token.length() + " caracteres) en el renglón " + i);
                        break;
                    }
                }
            }
            Matcher shape = JWT_SHAPE.matcher(line);
            if (shape.find()) {
                leaks.add("cadena con forma de JWT en el renglón " + i);
            }
            if (line.toLowerCase().contains("bearer ")) {
                leaks.add("encabezado Bearer en el renglón " + i);
            }
        }
        return leaks;
    }

    /** Mensaje, argumentos, MDC y texto de las excepciones (con sus causas) de cada registro capturado. */
    private List<String> everythingLogged() {
        List<String> lines = new ArrayList<>();
        for (ILoggingEvent event : new ArrayList<>(logs.list)) {
            lines.add(event.getFormattedMessage());
            lines.add(String.valueOf(event.getMessage()));
            if (event.getArgumentArray() != null) {
                Stream.of(event.getArgumentArray()).map(String::valueOf).forEach(lines::add);
            }
            lines.add(String.valueOf(event.getMDCPropertyMap()));
            for (IThrowableProxy t = event.getThrowableProxy(); t != null; t = t.getCause()) {
                lines.add(t.getClassName() + ": " + t.getMessage());
            }
        }
        return lines;
    }

    /** Deja en target/ lo que se registró durante el recorrido (ya verificado sin secretos) como evidencia. */
    private void writeEvidence() throws Exception {
        StringBuilder text = new StringBuilder("# Registros capturados durante el recorrido de autenticación de SEC-D02 (verificados sin secretos)\n");
        for (ILoggingEvent event : logs.list) {
            text.append(event.getLevel()).append(" | ").append(event.getLoggerName()).append(" | ").append(event.getFormattedMessage()).append('\n');
        }
        Path target = Path.of("target", "sec-d02-logs-capturados.txt");
        Files.createDirectories(target.getParent());
        Files.writeString(target, text.toString(), StandardCharsets.UTF_8);
    }

    // ---------------------------------------------------------------- utilidades del recorrido

    private record Session(String accessToken, String refreshToken, String userId) {}

    private static String credentials(String email, String password) {
        return "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}";
    }

    private Session login(String email, String password) throws Exception {
        return sessionOf(send("/api/auth/login", credentials(email, password), 200));
    }

    private Session refresh(String refreshToken) throws Exception {
        return sessionOf(send("/api/auth/refresh", "{\"refreshToken\":\"" + refreshToken + "\"}", 200));
    }

    private Session sessionOf(String body) {
        Map<?, ?> session = json.readValue(body, Map.class);
        Map<?, ?> user = (Map<?, ?>) session.get("user");
        return new Session((String) session.get("token"), (String) session.get("refreshToken"), (String) user.get("id"));
    }

    private String send(String path, String body, int expectedStatus) throws Exception {
        return send(path, body, expectedStatus, null);
    }

    private String send(String path, String body, int expectedStatus, String accessToken) throws Exception {
        var request = post(path).contentType(MediaType.APPLICATION_JSON).content(body);
        if (accessToken != null) {
            request = request.header("X-Auth-Token", accessToken);
        }
        MvcResult result = mvc.perform(request).andReturn();
        assertThat(result.getResponse().getStatus()).as("estado de %s", path).isEqualTo(expectedStatus);
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private String fetch(String path, String accessToken, int expectedStatus) throws Exception {
        MvcResult result = mvc.perform(get(path).header("X-Auth-Token", accessToken)).andReturn();
        assertThat(result.getResponse().getStatus()).as("estado de %s", path).isEqualTo(expectedStatus);
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private String resetTokenFromMailbox() throws Exception {
        try (Stream<Path> files = Files.list(mailbox)) {
            String content = Files.readString(files.findFirst().orElseThrow(), StandardCharsets.UTF_8);
            Matcher matcher = Pattern.compile("restablecer la contraseña es: (\\S+)").matcher(content);
            assertThat(matcher.find()).isTrue();
            return matcher.group(1);
        }
    }

    /** Token legítimo con el payload cambiado a mano (rol ADMIN) y la firma original. */
    private static String tamperRole(String token) {
        String[] parts = token.split("\\.");
        String payload = new String(java.util.Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8).replace("\"CUSTOMER\"", "\"ADMIN\"");
        return parts[0] + "." + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + "." + parts[2];
    }
}
