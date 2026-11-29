package com.petshop.app.service;

import com.petshop.app.config.BrokerCredentials;
import com.petshop.app.config.BrokerSecurity;
import com.petshop.app.dto.VentaRequest;
import com.petshop.app.model.CartItem;
import com.petshop.app.model.IdempotencyRecord;
import com.petshop.app.model.OutboxEvent;
import com.petshop.app.model.Order;
import com.petshop.app.model.Product;
import com.petshop.app.model.SiteSettings;
import com.petshop.app.payment.AuthResult;
import com.petshop.app.payment.GatewayFaultException;
import com.petshop.app.payment.PaymentGateway;
import com.petshop.app.payment.PaymentStatus;
import com.petshop.app.payment.mercadopago.MercadoPagoClient;
import com.petshop.app.payment.mercadopago.MercadoPagoSettings;
import com.petshop.app.repository.CartItemRepository;
import com.petshop.app.repository.CouponRepository;
import com.petshop.app.repository.IdempotencyRecordRepository;
import com.petshop.app.repository.OrderRepository;
import com.petshop.app.repository.OutboxEventRepository;
import com.petshop.app.repository.ProductRepository;
import com.petshop.app.repository.ProductVariantRepository;
import com.petshop.app.repository.ShippingZoneRepository;
import com.petshop.app.repository.SiteSettingsRepository;
import jakarta.jms.Connection;
import jakarta.jms.Message;
import jakarta.jms.MessageConsumer;
import jakarta.jms.Session;
import jakarta.jms.TextMessage;
import org.apache.activemq.artemis.api.core.QueueConfiguration;
import org.apache.activemq.artemis.api.core.RoutingType;
import org.apache.activemq.artemis.core.config.CoreAddressConfiguration;
import org.apache.activemq.artemis.core.config.impl.ConfigurationImpl;
import org.apache.activemq.artemis.core.server.embedded.EmbeddedActiveMQ;
import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.RecordComponent;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * SEC-I02: protección de datos en la mensajería Artemis.
 *
 * DADO que una operación de venta genera un evento, CUANDO el sistema lo publica en una cola de Artemis, ENTONCES el mensaje
 * contiene solo lo necesario para procesarlo: sin contraseñas, hashes, access tokens, refresh tokens ni credenciales.
 *
 * <b>Usa un broker REAL de prueba</b> (Artemis embebido, en memoria, en el mismo proceso, con la misma seguridad y las mismas
 * colas que la aplicación), no un mock. El recorrido es el de producción: el {@link VentaService} real genera el evento, el
 * {@link VentaEventPublisher} real lo guarda en la tabla outbox, el {@link OutboxRelay} real lo envía con el
 * {@code JmsTemplate} (usuario productor) y el test lo recibe del broker como lo haría el consumidor (usuario consumidor) y
 * lee el mensaje crudo, con su texto, sus propiedades y sus cabeceras. Solo la base de datos (mapas en memoria) y la
 * pasarela de pagos (simulada) no son reales. Todos los datos y secretos son ficticios y no se toca ningún sistema real.
 */
class MessagingDataProtectionSecI02Test {

    private static final int SERVER_ID = 83;
    private static final String URL = "vm://" + SERVER_ID;
    private static final String USER_ID = "u-sec-i02";

    // Secretos ficticios que existen en el sistema y que jamás deben viajar por la mensajería
    private static final String PASSWORD = "Ficticia-SECI02-Clave-8842";
    private static final String PASSWORD_HASH = new BCryptPasswordEncoder().encode(PASSWORD);
    private static final String ACCESS_TOKEN = new JwtUtil("clave-ficticia-seci02-solo-para-tests-0123456789", 60_000)
            .generateToken(USER_ID, "i02@ejemplo.test", "CUSTOMER");
    private static final String REFRESH_TOKEN = TokenHasher.newToken();
    private static final String MP_TOKEN = "TEST-0000000000000000-000000-ficticio-sec-i02";
    private static final BrokerCredentials BROKER = new BrokerCredentials("productor-i02", "clave-productor-ficticia-i02",
            "consumidor-i02", "clave-consumidor-ficticia-i02");
    private static final List<String> SECRETS = List.of(PASSWORD, PASSWORD_HASH, ACCESS_TOKEN, REFRESH_TOKEN, MP_TOKEN,
            BROKER.producerPassword(), BROKER.consumerPassword());

    /** Palabras y formatos que delatan una credencial en un mensaje. */
    private static final List<String> SENSITIVE_WORDS = List.of("password", "contraseña", "contrasena", "hash", "token", "secret", "bearer",
            "authorization", "credential", "apikey", "api_key", "access_token", "refresh", "$2a$", "$2b$", "eyJ", "TEST-");

    private final JsonMapper json = JsonMapper.builder().build();
    private final List<OutboxEvent> outboxTable = new ArrayList<>();
    private final Map<Long, Order> orders = new HashMap<>();
    private final Map<String, IdempotencyRecord> idempotency = new HashMap<>();
    private final AtomicLong ids = new AtomicLong(1);
    private final List<CartItem> cart = new ArrayList<>();
    private final AtomicReference<String> gatewayMode = new AtomicReference<>("OK");

    private EmbeddedActiveMQ broker;
    private ExecutorService executor;
    private OutboxEventRepository outbox;
    private VentaEventPublisher eventPublisher;
    private OutboxRelay relay;
    private VentaService service;
    private InMemoryStore store;
    private Product product;

    @BeforeEach
    void setUp() throws Exception {
        // Broker real: mismas colas y misma seguridad que la aplicación (BrokerSecurity), en memoria
        ConfigurationImpl config = new ConfigurationImpl();
        config.addAcceptorConfiguration("in-vm", URL);
        config.setPersistenceEnabled(false);
        for (String name : new String[] {VentaEventPublisher.VENTAS_CONFIRMADAS, VentaEventPublisher.VENTAS_CANCELADAS,
                VentaEventPublisher.PAGOS_FALLIDOS, BrokerSecurity.DEAD_LETTER_QUEUE}) {
            config.addAddressConfiguration(new CoreAddressConfiguration().setName(name).addRoutingType(RoutingType.ANYCAST)
                    .addQueueConfiguration(QueueConfiguration.of(name).setAddress(name).setRoutingType(RoutingType.ANYCAST).setDurable(false)));
        }
        BrokerSecurity.apply(config);
        broker = new EmbeddedActiveMQ().setConfiguration(config).setSecurityManager(BrokerSecurity.manager(BROKER.accounts()));
        broker.start();

        outbox = mock(OutboxEventRepository.class);
        when(outbox.save(any(OutboxEvent.class))).thenAnswer(inv -> {
            OutboxEvent saved = inv.getArgument(0);
            if (saved.id == null) {
                saved.id = (long) outboxTable.size() + 1;
                outboxTable.add(saved);
            }
            return saved;
        });
        when(outbox.findTop50BySentAtIsNullOrderByIdAsc()).thenAnswer(inv -> outboxTable.stream().filter(e -> e.sentAt == null).toList());

        eventPublisher = new VentaEventPublisher(outbox, json);
        relay = new OutboxRelay(outbox, jmsTemplate(BROKER.producerUser(), BROKER.producerPassword()));
        executor = Executors.newCachedThreadPool();
        service = newService();
    }

    @AfterEach
    void tearDown() throws Exception {
        executor.shutdownNow();
        broker.stop();
    }

    // ---------------------------------------------------------------- el criterio

    @Test
    void theThreeQueuesCarryOnlyTheDataNeededToProcessTheEventAndNoSecrets() throws Exception {
        // 1. Operaciones de venta con datos ficticios: una compra confirmada, su cancelación y un pago que falla del todo
        Order confirmed = service.crear(USER_ID, "clave-1", saleRequest()).order();
        service.cancelarPorSolicitud(confirmed);
        gatewayMode.set("DOWN");
        Order failed = service.crear(USER_ID, "clave-2", saleRequest()).order();
        failed.fecha = Instant.now().minusSeconds(120);
        for (int round = 0; round < 6 && VentaService.PAGO_PENDIENTE.equals(failed.estado); round++) {
            service.procesarPendientes();
        }
        assertThat(relay.entregarPendientes()).as("eventos entregados al broker real").isEqualTo(4);

        // 2. Capturar lo que hay en las colas del broker, como lo recibiría el consumidor
        List<Captured> confirmadas = drain(VentaEventPublisher.VENTAS_CONFIRMADAS);
        List<Captured> canceladas = drain(VentaEventPublisher.VENTAS_CANCELADAS);
        List<Captured> fallidas = drain(VentaEventPublisher.PAGOS_FALLIDOS);
        assertThat(confirmadas).hasSize(1);
        assertThat(canceladas).hasSize(2);   // la cancelación pedida y la del pago que no se pudo procesar
        assertThat(fallidas).hasSize(1);

        // 3-4. Inspeccionar el contenido completo (texto, propiedades y cabeceras) y comprobar que no hay nada confidencial
        List<Captured> all = new ArrayList<>();
        all.addAll(confirmadas);
        all.addAll(canceladas);
        all.addAll(fallidas);
        for (Captured message : all) {
            assertNoSecrets(message);
        }

        // 5. Mantiene los datos necesarios para procesar cada evento (y solo esos)
        Map<String, Object> confirmedBody = confirmadas.get(0).body;
        assertThat(confirmedBody.keySet()).containsExactlyInAnyOrder("ventaId", "userId", "total");
        assertThat(((Number) confirmedBody.get("ventaId")).longValue()).isEqualTo(confirmed.id);
        assertThat(confirmedBody.get("userId")).isEqualTo(USER_ID);
        assertThat(((Number) confirmedBody.get("total")).doubleValue()).isEqualTo(confirmed.total);

        Map<String, Object> cancelledBody = canceladas.get(0).body;
        assertThat(cancelledBody.keySet()).containsExactlyInAnyOrder("ventaId", "userId", "motivo");
        assertThat(((Number) cancelledBody.get("ventaId")).longValue()).isEqualTo(confirmed.id);
        assertThat(cancelledBody.get("userId")).isEqualTo(USER_ID);
        assertThat(String.valueOf(cancelledBody.get("motivo"))).isNotBlank();

        Map<String, Object> failedBody = fallidas.get(0).body;
        assertThat(failedBody.keySet()).containsExactlyInAnyOrder("ventaId", "userId", "idTransaccion", "intentos");
        assertThat(((Number) failedBody.get("ventaId")).longValue()).isEqualTo(failed.id);
        assertThat(failedBody.get("userId")).isEqualTo(USER_ID);
        assertThat(failedBody.get("idTransaccion")).isEqualTo(failed.idTransaccion);
        assertThat(((Number) failedBody.get("intentos")).intValue()).isEqualTo(3);
    }

    @Test
    void theMessageOnTheBrokerIsExactlyTheTextStoredInTheOutboxPlusAnEventId() throws Exception {
        service.crear(USER_ID, "clave-3", saleRequest());
        relay.entregarPendientes();

        Captured message = drain(VentaEventPublisher.VENTAS_CONFIRMADAS).get(0);

        OutboxEvent stored = outboxTable.get(0);
        assertThat(message.text).isEqualTo(stored.payload);
        assertThat(message.properties).containsOnlyKeys("eventId");
        assertThat(message.properties.get("eventId")).isEqualTo(stored.eventId);
        assertThat(message.isTextMessage).as("TextMessage con JSON, no un objeto Java serializado").isTrue();
    }

    @Test
    void theEventClassesDeclareOnlyTheAllowedFieldsSoNoSecretCanBeAddedByAccident() {
        assertThat(components(VentaEvents.VentaConfirmada.class)).containsExactlyInAnyOrder("ventaId", "userId", "total");
        assertThat(components(VentaEvents.VentaCancelada.class)).containsExactlyInAnyOrder("ventaId", "userId", "motivo");
        assertThat(components(VentaEvents.PagoFallido.class)).containsExactlyInAnyOrder("ventaId", "userId", "idTransaccion", "intentos");
    }

    // ---------------------------------------------------------------- el rastro de errores no filtra credenciales

    @Test
    void ifTheBrokerRejectsTheCredentialsTheErrorKeptInTheOutboxDoesNotContainAnyPassword() {
        String wrongPassword = "clave-incorrecta-ficticia-i02";
        OutboxRelay relayWithWrongPassword = new OutboxRelay(outbox, jmsTemplate(BROKER.producerUser(), wrongPassword));
        eventPublisher.onVentaConfirmada(new VentaEvents.VentaConfirmada(1L, USER_ID, 100.0));

        int delivered = relayWithWrongPassword.entregarPendientes();

        OutboxEvent event = outboxTable.get(0);
        assertThat(delivered).isZero();
        assertThat(event.sentAt).as("sigue pendiente: no se pierde").isNull();
        assertThat(event.lastError).isNotBlank();
        assertThat(event.lastError).doesNotContain(wrongPassword).doesNotContain(BROKER.producerPassword()).doesNotContain(BROKER.consumerPassword());
    }

    // ---------------------------------------------------------------- comportamiento actual que conviene conocer

    /**
     * HALLAZGO SEC-I02-H1 (documenta el comportamiento ACTUAL, no el deseado): en una compra de invitado el {@code userId} del
     * evento es {@code "guest:<X-Guest-Id>"}, y ese valor es el mismo que el navegador envía para ver su pedido. No es una
     * contraseña ni un token, pero es un identificador con poder de acceso sobre ese pedido y viaja por la cola y la tabla outbox.
     */
    @Test
    void currentBehaviorAGuestPurchaseCarriesTheGuestIdentifierInTheEvent() throws Exception {
        // El carrito de un invitado no está en la base: vive en memoria, bajo "guest:<X-Guest-Id>"
        store.carts.put("guest:identificador-ficticio", new ArrayList<>(List.of(new CartItem("p1", "Collar", "accesorios", 1, 1000.0))));
        VentaService.VentaOutcome outcome = service.crear("guest:identificador-ficticio", "clave-4", saleRequest());
        assertThat(outcome.isProblem()).as("la compra de invitado debe concretarse: %s %s", outcome.problemSlug(), outcome.problemDetail()).isFalse();
        relay.entregarPendientes();

        Captured message = drain(VentaEventPublisher.VENTAS_CONFIRMADAS).get(0);

        assertThat(message.body.get("userId")).isEqualTo("guest:identificador-ficticio");
    }

    // ---------------------------------------------------------------- utilidades

    private record Captured(String queue, String text, Map<String, Object> body, Map<String, String> properties, Map<String, String> headers,
                            boolean isTextMessage) {}

    private void assertNoSecrets(Captured message) {
        // Todo lo que viaja: el cuerpo, las propiedades y las cabeceras JMS, en un solo texto
        String everything = message.text + " " + message.properties + " " + message.headers;
        for (String secret : SECRETS) {
            assertThat(everything).as("cola %s: el mensaje no debe contener un secreto del sistema", message.queue).doesNotContain(secret);
        }
        String lower = everything.toLowerCase();
        for (String word : SENSITIVE_WORDS) {
            assertThat(lower).as("cola %s: el mensaje no debe contener «%s»", message.queue, word).doesNotContain(word.toLowerCase());
        }
        // Y tampoco una cadena con forma de JWT (tres partes en base64url separadas por puntos)
        assertThat(message.text).doesNotContainPattern("[A-Za-z0-9_-]{15,}\\.[A-Za-z0-9_-]{15,}\\.[A-Za-z0-9_-]{15,}");
    }

    /** Recibe de la cola todos los mensajes que hay, con el usuario consumidor, y los devuelve tal como llegaron. */
    private List<Captured> drain(String queue) throws Exception {
        List<Captured> messages = new ArrayList<>();
        try (Connection connection = new ActiveMQConnectionFactory(URL).createConnection(BROKER.consumerUser(), BROKER.consumerPassword())) {
            connection.start();
            Session session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE);
            try (MessageConsumer consumer = session.createConsumer(session.createQueue(queue))) {
                for (Message message = consumer.receive(3000); message != null; message = consumer.receive(500)) {
                    String text = message instanceof TextMessage textMessage ? textMessage.getText() : "";
                    Map<String, Object> body = text.isBlank() ? Map.of() : json.readValue(text, Map.class);
                    Map<String, String> properties = new LinkedHashMap<>();
                    for (String name : Collections.list((java.util.Enumeration<String>) message.getPropertyNames())) {
                        if (!name.startsWith("JMSX") && !name.startsWith("_AMQ") && !name.startsWith("_HQ")) {
                            properties.put(name, String.valueOf(message.getObjectProperty(name)));
                        }
                    }
                    Map<String, String> headers = new LinkedHashMap<>();
                    headers.put("JMSType", String.valueOf(message.getJMSType()));
                    headers.put("JMSCorrelationID", String.valueOf(message.getJMSCorrelationID()));
                    headers.put("JMSReplyTo", String.valueOf(message.getJMSReplyTo()));
                    headers.put("JMSDestination", String.valueOf(message.getJMSDestination()));
                    messages.add(new Captured(queue, text, body, properties, headers, message instanceof TextMessage));
                }
            }
        }
        return messages;
    }

    private static Set<String> components(Class<? extends Record> type) {
        Set<String> names = new TreeSet<>();
        Arrays.stream(type.getRecordComponents()).map(RecordComponent::getName).forEach(names::add);
        return names;
    }

    private static JmsTemplate jmsTemplate(String user, String password) {
        return new JmsTemplate(new ActiveMQConnectionFactory(URL, user, password));
    }

    private VentaRequest saleRequest() {
        VentaRequest request = new VentaRequest();
        request.nombre = "Cliente Ficticio";
        request.direccion = "Calle Ficticia 123";
        request.ciudad = "CABA";
        request.codigoPostal = "1425";
        request.medioPago = "tok_aprobado";
        return request;
    }

    /** El VentaService real, con la pasarela simulada y repositorios en memoria. Sus eventos van al VentaEventPublisher real. */
    private VentaService newService() {
        OrderRepository orderRepository = mock(OrderRepository.class);
        CartItemRepository cartItemRepository = mock(CartItemRepository.class);
        ProductRepository productRepository = mock(ProductRepository.class);
        ProductVariantRepository variantRepository = mock(ProductVariantRepository.class);
        CouponRepository couponRepository = mock(CouponRepository.class);
        IdempotencyRecordRepository idempotencyRepository = mock(IdempotencyRecordRepository.class);
        SiteSettingsRepository settingsRepository = mock(SiteSettingsRepository.class);
        ShippingZoneRepository zoneRepository = mock(ShippingZoneRepository.class);

        cart.clear();
        cart.add(new CartItem("p1", "Collar", "accesorios", 2, 1000.0));
        product = new Product("p1", "Collar", "Marca", 1000.0, null, 4.5, "/img.jpg", null, "accesorios", 100);
        when(productRepository.findById("p1")).thenReturn(Optional.of(product));
        when(productRepository.reservar(anyString(), anyInt())).thenAnswer(inv -> {
            int quantity = inv.getArgument(1);
            if (product.stock < quantity) {
                return 0;
            }
            product.stock -= quantity;
            return 1;
        });
        when(productRepository.liberar(anyString(), anyInt())).thenAnswer(inv -> {
            product.stock += (int) inv.getArgument(1);
            return 1;
        });
        when(variantRepository.findByProductId(anyString())).thenReturn(List.of());
        when(cartItemRepository.findByUserId(anyString())).thenAnswer(inv -> new ArrayList<>(cart));
        when(orderRepository.save(any(Order.class))).thenAnswer(inv -> {
            Order saved = inv.getArgument(0);
            if (saved.id == null) {
                saved.id = ids.getAndIncrement();
            }
            orders.put(saved.id, saved);
            return saved;
        });
        when(orderRepository.findById(anyLong())).thenAnswer(inv -> Optional.ofNullable(orders.get(inv.<Long>getArgument(0))));
        when(orderRepository.findByEstado(anyString())).thenAnswer(inv -> orders.values().stream().filter(o -> inv.getArgument(0).equals(o.estado)).toList());
        when(idempotencyRepository.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(idempotency.get(inv.<String>getArgument(0))));
        when(idempotencyRepository.save(any(IdempotencyRecord.class))).thenAnswer(inv -> {
            IdempotencyRecord record = inv.getArgument(0);
            idempotency.put(record.idemKey, record);
            return record;
        });
        when(settingsRepository.findById(SiteSettings.SINGLETON_ID)).thenReturn(Optional.empty());
        ShopRules shopRules = new ShopRules(settingsRepository, productRepository, variantRepository, zoneRepository);

        PaymentGateway gateway = mock(PaymentGateway.class);
        when(gateway.autorizar(anyString(), anyDouble(), any())).thenAnswer(inv -> {
            if ("DOWN".equals(gatewayMode.get())) {
                throw new GatewayFaultException(GatewayFaultException.UNAVAILABLE, "pasarela caída");
            }
            return new AuthResult(PaymentStatus.APROBADO, null);
        });
        when(gateway.consultarPago(anyString())).thenReturn(Optional.empty());

        // Igual que Spring: cada evento de dominio llega al @EventListener del VentaEventPublisher
        ApplicationEventPublisher bridge = new ApplicationEventPublisher() {
            @Override
            public void publishEvent(Object event) {
                if (event instanceof VentaEvents.VentaConfirmada e) {
                    eventPublisher.onVentaConfirmada(e);
                } else if (event instanceof VentaEvents.VentaCancelada e) {
                    eventPublisher.onVentaCancelada(e);
                } else if (event instanceof VentaEvents.PagoFallido e) {
                    eventPublisher.onPagoFallido(e);
                }
            }
        };
        // El token de MercadoPago ficticio vive en la configuración del sistema: tampoco debe viajar por la cola
        MercadoPagoSettings paymentSettings = new MercadoPagoSettings(MP_TOKEN, "https://api.mercadopago.com", 30, "http://localhost:5173", "", true);
        store = new InMemoryStore();
        return new VentaService(orderRepository, cartItemRepository, store, productRepository, variantRepository, couponRepository,
                idempotencyRepository, gateway, executor, bridge, mock(RouletteService.class), shopRules, mock(MercadoPagoClient.class),
                paymentSettings, 2_000, 3, 0);
    }
}
