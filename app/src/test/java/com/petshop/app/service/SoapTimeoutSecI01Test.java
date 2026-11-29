package com.petshop.app.service;

import com.petshop.app.config.PaymentConfig;
import com.petshop.app.config.SoapConfig;
import com.petshop.app.controller.VentaController;
import com.petshop.app.model.CartItem;
import com.petshop.app.model.IdempotencyRecord;
import com.petshop.app.model.Order;
import com.petshop.app.model.Product;
import com.petshop.app.payment.GatewayFaultException;
import com.petshop.app.payment.PaymentGateway;
import com.petshop.app.payment.mercadopago.MercadoPagoClient;
import com.petshop.app.payment.mercadopago.MercadoPagoSettings;
import com.petshop.app.payment.soap.SoapPaymentGateway;
import com.petshop.app.repository.CartItemRepository;
import com.petshop.app.repository.CouponRepository;
import com.petshop.app.repository.IdempotencyRecordRepository;
import com.petshop.app.repository.OrderRepository;
import com.petshop.app.repository.ProductRepository;
import com.petshop.app.repository.ProductVariantRepository;
import com.petshop.app.repository.ShippingZoneRepository;
import com.petshop.app.repository.SiteSettingsRepository;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.webservices.client.WebServiceTemplateBuilder;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.oxm.jaxb.Jaxb2Marshaller;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * SEC-I01: manejo seguro de fallas en la integración SOAP de pagos.
 *
 * DADO un cliente ficticio que compra, CUANDO la pasarela SOAP supera el timeout configurado o no responde, ENTONCES la
 * aplicación no confirma el pago por error ni deja el pedido en un estado inconsistente.
 *
 * Es una prueba de punta a punta de la parte de pagos, con piezas reales: el {@link VentaController} y el
 * {@link VentaService} reales, el {@link SoapPaymentGateway} real y la plantilla SOAP construida por el propio
 * {@link SoapConfig} (con sus timeouts de conexión y de lectura) y el hilo de pagos de {@link PaymentConfig}. Solo la
 * pasarela remota es simulada: un servidor HTTP local que recibe el sobre SOAP y no contesta nunca, o un puerto cerrado.
 * La base de datos son repositorios en memoria. No se hace ningún pago real y no se cambia ningún timeout: los valores salen
 * del {@code application.properties} que se publica.
 */
class SoapTimeoutSecI01Test {

    /** Valores publicados en application.properties (no se modifican en el test). */
    private static final Properties SHIPPED = shippedProperties();
    private static final long CHECKOUT_TIMEOUT_MS = Long.parseLong(SHIPPED.getProperty("petshop.payments.timeout-ms").trim());
    private static final long SOAP_READ_TIMEOUT_MS = Long.parseLong(SHIPPED.getProperty("petshop.payments.soap-read-timeout-ms").trim());
    private static final int MAX_ATTEMPTS = Integer.parseInt(SHIPPED.getProperty("petshop.payments.max-attempts").trim());
    private static final long MIN_PENDING_AGE_MS = Long.parseLong(SHIPPED.getProperty("petshop.payments.min-pending-age-ms").trim());

    private static final String USER_ID = "user-sec-i01";
    private static final String SALE_JSON = "{\"nombre\":\"Cliente Ficticio\",\"direccion\":\"Calle Ficticia 123\",\"ciudad\":\"CABA\","
            + "\"codigoPostal\":\"1425\",\"medioPago\":\"tok_aprobado\"}";

    private final Map<Long, Order> orders = new HashMap<>();
    private final Map<String, IdempotencyRecord> idempotency = new HashMap<>();
    private final AtomicLong ids = new AtomicLong(1);
    private final List<CartItem> cart = new ArrayList<>();
    private final AtomicInteger deletedOrders = new AtomicInteger();
    private final AtomicInteger soapRequestsReceived = new AtomicInteger();
    private final CountDownLatch releaseHangingServer = new CountDownLatch(1);

    private HttpServer fakeSoapServer;
    private ExecutorService paymentExecutor;
    private ApplicationEventPublisher publisher;
    private Product product;
    private OrderRepository orderRepository;
    private VentaService service;
    private MockMvc mvc;
    private String token;
    private String soapUrlOfTheSilentServer;

    /**
     * La primera llamada SOAP de la JVM paga el arranque en frío de JAXB y de las fábricas XML (varios segundos). Se hace acá,
     * contra un puerto cerrado, para que ese costo no se sume a lo que miden los tests de timeout.
     */
    @BeforeAll
    static void warmUpTheSoapStack() throws Exception {
        SoapConfig config = new SoapConfig();
        Jaxb2Marshaller marshaller = config.pagosMarshaller();
        marshaller.afterPropertiesSet();
        PaymentGateway gateway = new SoapPaymentGateway(config.pagosWebServiceTemplate(new WebServiceTemplateBuilder(), marshaller,
                "http://127.0.0.1:" + closedPort() + "/ws", SOAP_READ_TIMEOUT_MS));
        try {
            gateway.autorizar("tx-calentamiento", 1.0, "tok_aprobado");
        } catch (GatewayFaultException expected) {
            // la pasarela de calentamiento no existe: lo único que importa es haber inicializado las librerías
        }
        // Lo mismo con Spring MVC y Mockito: el primer uso en la JVM tarda varios segundos y no es lo que se quiere medir
        JwtUtil jwt = new JwtUtil("clave-ficticia-seci01-solo-para-tests-0123456789", 60_000);
        MockMvcBuilders.standaloneSetup(new VentaController(mock(VentaService.class), mock(OrderRepository.class), jwt, new AdminGuard(jwt)))
                .build().perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/ventas"));
    }

    @BeforeEach
    void setUp() throws Exception {
        // Servidor SOAP simulado: recibe el pedido y no responde nunca (hasta que el test lo suelte al terminar)
        fakeSoapServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        fakeSoapServer.setExecutor(Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "soap-simulado");
            thread.setDaemon(true);
            return thread;
        }));
        fakeSoapServer.createContext("/ws", exchange -> {
            exchange.getRequestBody().readAllBytes();
            soapRequestsReceived.incrementAndGet();
            try {
                releaseHangingServer.await(60, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        fakeSoapServer.start();
        soapUrlOfTheSilentServer = "http://127.0.0.1:" + fakeSoapServer.getAddress().getPort() + "/ws";

        paymentExecutor = new PaymentConfig().paymentExecutor(32);
        publisher = mock(ApplicationEventPublisher.class);
        service = newService(soapGateway(soapUrlOfTheSilentServer));
        token = new JwtUtil("clave-ficticia-seci01-solo-para-tests-0123456789", 60_000).generateToken(USER_ID, "i01@ejemplo.test", "CUSTOMER");
        mvc = MockMvcBuilders.standaloneSetup(new VentaController(service, orderRepository,
                new JwtUtil("clave-ficticia-seci01-solo-para-tests-0123456789", 60_000),
                new AdminGuard(new JwtUtil("clave-ficticia-seci01-solo-para-tests-0123456789", 60_000)))).build();
    }

    @AfterEach
    void tearDown() {
        releaseHangingServer.countDown();
        fakeSoapServer.stop(0);
        paymentExecutor.shutdownNow();
    }

    // ---------------------------------------------------------------- el timeout configurado

    @Test
    void theShippedConfigurationIsFiveSecondsForTheCheckoutAndForTheSoapRead() {
        assertThat(CHECKOUT_TIMEOUT_MS).isEqualTo(5_000);
        assertThat(SOAP_READ_TIMEOUT_MS).isEqualTo(5_000);
    }

    @Test
    void theSoapClientGivesUpWhenTheGatewayDoesNotAnswerWithinTheConfiguredReadTimeout() {
        PaymentGateway gateway = soapGateway(soapUrlOfTheSilentServer);

        long start = System.nanoTime();
        assertThatThrownBy(() -> gateway.autorizar("tx-ficticia-1", 2000.0, "tok_aprobado"))
                .isInstanceOfSatisfying(GatewayFaultException.class, e -> assertThat(e.getCode()).isEqualTo(GatewayFaultException.UNAVAILABLE));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(soapRequestsReceived.get()).as("el sobre SOAP sí llegó al servidor simulado").isEqualTo(1);
        assertThat(elapsedMs).as("corta al cumplirse el timeout, ni antes ni mucho después").isBetween(SOAP_READ_TIMEOUT_MS - 300, SOAP_READ_TIMEOUT_MS + 3_000);
    }

    // ---------------------------------------------------------------- la compra cuando la pasarela no responde

    @Test
    void whenTheGatewayNeverAnswersTheSaleIsNotPaidAndStaysPendingWithTheStockReserved() throws Exception {
        long start = System.nanoTime();
        MvcResult result = buy("clave-1");
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        // 1. Se respetó el timeout configurado (el checkout espera 5 s, no 30 ni indefinidamente)
        assertThat(elapsedMs).isBetween(CHECKOUT_TIMEOUT_MS - 300, CHECKOUT_TIMEOUT_MS + 3_000);
        assertThat(soapRequestsReceived.get()).isEqualTo(1);

        // 2. La compra NO quedó pagada sin confirmación
        assertThat(result.getResponse().getStatus()).as("202 Accepted: recibida, pago pendiente").isEqualTo(202);
        Order order = onlyOrder();
        assertThat(order.estadoPago).isEqualTo("PENDIENTE").isNotEqualTo("APROBADO");
        assertThat(order.estado).isNotEqualTo("COMPLETADA").isNotEqualTo("ENVIADA");

        // 3. El pedido quedó en un estado controlado y consistente
        assertThat(order.estado).isEqualTo(VentaService.PAGO_PENDIENTE);
        assertThat(order.id).isNotNull();
        assertThat(deletedOrders.get()).as("el pedido no se borró").isZero();
        assertThat(product.stock).as("las 2 unidades siguen reservadas: ni vendidas ni devueltas todavía").isEqualTo(8);
        verify(publisher, never()).publishEvent(any(Object.class));   // no se anunció ninguna venta confirmada

        // 4. No se exponen errores internos al cliente
        assertNothingInternalIsExposed(result);
    }

    @Test
    void whenTheGatewayIsDownTheSaleAlsoStaysPendingAndNothingInternalLeaks() throws Exception {
        service = newService(soapGateway("http://127.0.0.1:" + closedPort() + "/ws"));
        mvc = MockMvcBuilders.standaloneSetup(new VentaController(service, orderRepository, new JwtUtil("clave-ficticia-seci01-solo-para-tests-0123456789", 60_000),
                new AdminGuard(new JwtUtil("clave-ficticia-seci01-solo-para-tests-0123456789", 60_000)))).build();

        MvcResult result = buy("clave-2");

        assertThat(result.getResponse().getStatus()).isEqualTo(202);
        Order order = onlyOrder();
        assertThat(order.estado).isEqualTo(VentaService.PAGO_PENDIENTE);
        assertThat(order.estadoPago).isEqualTo("PENDIENTE");
        assertThat(product.stock).isEqualTo(8);
        assertNothingInternalIsExposed(result);
    }

    @Test
    void ifTheGatewayStaysDownTheRetriesEndWithACancelledSaleAndTheStockReturned() throws Exception {
        service = newService(soapGateway("http://127.0.0.1:" + closedPort() + "/ws"));
        mvc = MockMvcBuilders.standaloneSetup(new VentaController(service, orderRepository, new JwtUtil("clave-ficticia-seci01-solo-para-tests-0123456789", 60_000),
                new AdminGuard(new JwtUtil("clave-ficticia-seci01-solo-para-tests-0123456789", 60_000)))).build();
        buy("clave-3");
        Order order = onlyOrder();
        // Pasó más tiempo que la antigüedad mínima que exige el reintento automático
        order.fecha = Instant.now().minusMillis(MIN_PENDING_AGE_MS + 60_000);

        for (int round = 0; round < MAX_ATTEMPTS + 2 && VentaService.PAGO_PENDIENTE.equals(order.estado); round++) {
            service.procesarPendientes();
        }

        // Nunca se cobró: la venta termina cancelada de forma controlada y se libera el stock reservado
        assertThat(order.estado).isEqualTo(VentaService.CANCELADA);
        assertThat(order.estadoPago).isEqualTo("CANCELADO").isNotEqualTo("APROBADO");
        assertThat(order.intentosPago).isEqualTo(MAX_ATTEMPTS);
        assertThat(product.stock).isEqualTo(10);
        ArgumentCaptor<Object> events = ArgumentCaptor.forClass(Object.class);
        verify(publisher, atLeastOnce()).publishEvent(events.capture());
        assertThat(events.getAllValues()).hasAtLeastOneElementOfType(VentaEvents.PagoFallido.class)
                .hasAtLeastOneElementOfType(VentaEvents.VentaCancelada.class).noneMatch(e -> e instanceof VentaEvents.VentaConfirmada);
    }

    // ---------------------------------------------------------------- utilidades

    private MvcResult buy(String idempotencyKey) throws Exception {
        return mvc.perform(post("/api/v1/ventas").header("X-Auth-Token", token).header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON).content(SALE_JSON)).andReturn();
    }

    private Order onlyOrder() {
        assertThat(orders).as("debe haber exactamente un pedido guardado").hasSize(1);
        return orders.values().iterator().next();
    }

    /** La respuesta que recibe el cliente no trae nada de la falla interna: ni la excepción, ni la URL de la pasarela, ni el motivo técnico. */
    private void assertNothingInternalIsExposed(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        String headers = String.valueOf(result.getResponse().getHeaderNames().stream().map(h -> h + "=" + result.getResponse().getHeader(h)).toList());
        for (String internal : new String[] {"Exception", "java.", "javax.", "org.springframework", "SocketTimeout", "Read timed out", "Connection refused",
                "Pasarela inaccesible", "PG-503", "127.0.0.1", "localhost", "/ws", "stack", "at com.petshop"}) {
            assertThat(body).as("cuerpo de la respuesta").doesNotContain(internal);
            assertThat(headers).as("headers de la respuesta").doesNotContain(internal);
        }
        assertThat(body).contains("PAGO_PENDIENTE");   // el cliente ve un estado entendible, no un error
    }

    private PaymentGateway soapGateway(String url) {
        SoapConfig config = new SoapConfig();
        Jaxb2Marshaller marshaller = config.pagosMarshaller();
        try {
            marshaller.afterPropertiesSet();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        return new SoapPaymentGateway(config.pagosWebServiceTemplate(new WebServiceTemplateBuilder(), marshaller, url, SOAP_READ_TIMEOUT_MS));
    }

    private VentaService newService(PaymentGateway gateway) {
        orderRepository = mock(OrderRepository.class);
        CartItemRepository cartItemRepository = mock(CartItemRepository.class);
        ProductRepository productRepository = mock(ProductRepository.class);
        ProductVariantRepository variantRepository = mock(ProductVariantRepository.class);
        CouponRepository couponRepository = mock(CouponRepository.class);
        IdempotencyRecordRepository idempotencyRepository = mock(IdempotencyRecordRepository.class);
        SiteSettingsRepository settingsRepository = mock(SiteSettingsRepository.class);
        ShippingZoneRepository zoneRepository = mock(ShippingZoneRepository.class);
        orders.clear();
        cart.clear();
        cart.add(new CartItem("p1", "Collar", "accesorios", 2, 1000.0));
        product = new Product("p1", "Collar", "Marca", 1000.0, null, 4.5, "/img.jpg", null, "accesorios", 10);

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
        when(cartItemRepository.findByUserId(USER_ID)).thenAnswer(inv -> new ArrayList<>(cart));
        when(orderRepository.save(any(Order.class))).thenAnswer(inv -> {
            Order saved = inv.getArgument(0);
            if (saved.id == null) {
                saved.id = ids.getAndIncrement();
            }
            orders.put(saved.id, saved);
            return saved;
        });
        org.mockito.Mockito.doAnswer(inv -> {
            deletedOrders.incrementAndGet();
            orders.remove(((Order) inv.getArgument(0)).id);
            return null;
        }).when(orderRepository).delete(any(Order.class));
        when(orderRepository.findById(anyLong())).thenAnswer(inv -> Optional.ofNullable(orders.get(inv.<Long>getArgument(0))));
        when(orderRepository.findByEstado(anyString())).thenAnswer(inv -> orders.values().stream().filter(o -> inv.getArgument(0).equals(o.estado)).toList());
        when(idempotencyRepository.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(idempotency.get(inv.<String>getArgument(0))));
        when(idempotencyRepository.save(any(IdempotencyRecord.class))).thenAnswer(inv -> {
            IdempotencyRecord record = inv.getArgument(0);
            idempotency.put(record.idemKey, record);
            return record;
        });
        when(settingsRepository.findById(com.petshop.app.model.SiteSettings.SINGLETON_ID)).thenReturn(Optional.empty());
        ShopRules shopRules = new ShopRules(settingsRepository, productRepository, variantRepository, zoneRepository);
        MercadoPagoSettings paymentSettings = new MercadoPagoSettings("", "https://api.mercadopago.com", 30, "http://localhost:5173", "", true);

        return new VentaService(orderRepository, cartItemRepository, new InMemoryStore(), productRepository, variantRepository, couponRepository,
                idempotencyRepository, gateway, paymentExecutor, publisher, mock(RouletteService.class), shopRules,
                mock(MercadoPagoClient.class), paymentSettings, CHECKOUT_TIMEOUT_MS, MAX_ATTEMPTS, MIN_PENDING_AGE_MS);
    }

    /** Un puerto en el que no escucha nadie (la conexión se rechaza de inmediato). */
    private static int closedPort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    private static Properties shippedProperties() {
        try (InputStream in = SoapTimeoutSecI01Test.class.getResourceAsStream("/application.properties")) {
            Properties properties = new Properties();
            properties.load(in);
            return properties;
        } catch (Exception e) {
            throw new AssertionError("No se pudo leer application.properties", e);
        }
    }
}
