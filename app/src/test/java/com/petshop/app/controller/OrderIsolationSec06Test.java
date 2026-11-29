package com.petshop.app.controller;

import com.petshop.app.dto.VentaDTO;
import com.petshop.app.model.Order;
import com.petshop.app.repository.OrderRepository;
import com.petshop.app.repository.ProductRepository;
import com.petshop.app.service.AdminGuard;
import com.petshop.app.service.JwtUtil;
import com.petshop.app.service.VentaService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * SEC-W06: aislamiento de pedidos entre clientes.
 *
 * DADO dos clientes autenticados A y B con pedidos distintos, CUANDO B consulta {@code GET /api/orders/me}, ENTONCES recibe
 * solo los pedidos de B, sin información de A. También se revisan los endpoints de pedidos individuales que existen
 * ({@code /api/v1/ventas/{id}} y sus operaciones): validan que el pedido sea del que lo pide.
 *
 * Usa los controladores reales detrás de MockMvc y los tokens reales del JwtUtil enviados en {@code X-Auth-Token}. El
 * repositorio es una "tabla" en memoria que filtra de verdad por usuario: si un controlador consultara «todos los pedidos»
 * en lugar de «los de este usuario», el test lo vería. Los clientes y los pedidos son ficticios.
 */
class OrderIsolationSec06Test {

    private static final String SECRET = "clave-ficticia-sec06-solo-para-tests-0123456789";

    private static final String A = "u-cliente-A-sec06";
    private static final String B = "u-cliente-B-sec06";

    // Marcas únicas que identifican a cada cliente en cualquier respuesta
    private static final String A_PRODUCT = "prod-solo-de-A";
    private static final String B_PRODUCT = "prod-solo-de-B";
    private static final String A_COUPON = "CUPON-SOLO-DE-A";
    private static final String A_NAME = "Nombre Ficticio Cliente A";
    private static final String A_ADDRESS = "Calle Ficticia de A 111";
    private static final String B_NAME = "Nombre Ficticio Cliente B";

    private final List<Order> table = new ArrayList<>();      // la tabla orders
    private JwtUtil jwtUtil;
    private VentaService ventaService;
    private MockMvc mvc;
    private String tokenA;
    private String tokenB;
    private String tokenAdmin;

    private Order orderA1;
    private Order orderA2;
    private Order orderB1;

    @BeforeEach
    void setUp() {
        jwtUtil = new JwtUtil(SECRET, 60_000);
        tokenA = jwtUtil.generateToken(A, "a.sec06@ejemplo.test", "CUSTOMER");
        tokenB = jwtUtil.generateToken(B, "b.sec06@ejemplo.test", "CUSTOMER");
        tokenAdmin = jwtUtil.generateToken("u-admin-sec06", "admin.sec06@ejemplo.test", "ADMIN");

        orderA1 = order(101L, A, A_PRODUCT, 11111.0, A_NAME, A_ADDRESS, A_COUPON);
        orderA2 = order(102L, A, A_PRODUCT, 22222.0, A_NAME, A_ADDRESS, A_COUPON);
        orderB1 = order(201L, B, B_PRODUCT, 3333.0, B_NAME, "Calle Ficticia de B 222", null);
        table.addAll(List.of(orderA1, orderA2, orderB1, order(301L, "guest:invitado-ficticio", "prod-de-invitado", 444.0, "Invitado Ficticio", "Calle Invitado 1", null)));

        OrderRepository repository = mock(OrderRepository.class);
        when(repository.findByUserIdOrderByFechaDesc(anyString())).thenAnswer(i -> table.stream().filter(o -> o.userId.equals(i.getArgument(0))).toList());
        when(repository.findAllByOrderByFechaDesc()).thenAnswer(i -> new ArrayList<>(table));
        when(repository.findAll()).thenAnswer(i -> new ArrayList<>(table));
        when(repository.findById(anyLong())).thenAnswer(i -> table.stream().filter(o -> o.id.equals(i.getArgument(0))).findFirst());

        ventaService = mock(VentaService.class);
        when(ventaService.toDto(any(Order.class))).thenAnswer(i -> VentaDTO.from(i.getArgument(0), productId -> productId));
        AdminGuard guard = new AdminGuard(jwtUtil);
        mvc = MockMvcBuilders.standaloneSetup(
                new OrderController(repository, mock(ProductRepository.class), jwtUtil, guard, ventaService),
                new VentaController(ventaService, repository, jwtUtil, guard)).build();
    }

    // ---------------------------------------------------------------- el criterio: GET /api/orders/me

    @Test
    void clientBSeesExactlyTheirOwnOrdersAndNothingOfClientA() throws Exception {
        MvcResult result = mvc.perform(get("/api/orders/me").header("X-Auth-Token", tokenB)).andReturn();
        String body = body(result);

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        // 4. aparecen sus pedidos
        assertThat(body).contains(B_PRODUCT).contains("\"id\":201").contains("3333");
        // 5. no aparece nada del cliente A
        assertThat(body).doesNotContain(A_PRODUCT).doesNotContain(A_COUPON).doesNotContain(A_NAME).doesNotContain(A_ADDRESS)
                .doesNotContain("\"id\":101").doesNotContain("\"id\":102").doesNotContain("11111").doesNotContain("22222").doesNotContain(A);
        assertThat(occurrences(body, "\"id\":")).as("cantidad de pedidos devueltos").isEqualTo(1);
    }

    @Test
    void clientASeesOnlyTheirTwoOrdersAndNothingOfClientB() throws Exception {
        String body = body(mvc.perform(get("/api/orders/me").header("X-Auth-Token", tokenA)).andReturn());

        assertThat(occurrences(body, "\"id\":")).isEqualTo(2);
        assertThat(body).contains(A_PRODUCT).doesNotContain(B_PRODUCT).doesNotContain(B_NAME).doesNotContain(B);
    }

    @Test
    void theIdentityComesFromTheSignedTokenAndCannotBeChosenByTheCaller() throws Exception {
        // Aunque el cliente B pida "como si fuera A" por parámetros o headers, solo cuenta el token
        MvcResult result = mvc.perform(get("/api/orders/me").param("userId", A).param("user", A)
                .header("X-Auth-Token", tokenB).header("X-User-Id", A).header("X-Guest-Id", "otro")).andReturn();
        String body = body(result);

        assertThat(body).contains(B_PRODUCT).doesNotContain(A_PRODUCT).doesNotContain(A_NAME);
    }

    @Test
    void theCustomerViewNeverExposesUserIdTransactionOrShippingData() throws Exception {
        String body = body(mvc.perform(get("/api/orders/me").header("X-Auth-Token", tokenB)).andReturn());

        assertThat(body).doesNotContain("\"userId\"").doesNotContain("idTransaccion").doesNotContain("shippingName")
                .doesNotContain("shippingAddress").doesNotContain(B_NAME).doesNotContain("Calle Ficticia de B 222");
    }

    @Test
    void aNewCustomerWithoutOrdersGetsAnEmptyListNotSomeoneElsesOrders() throws Exception {
        String newcomer = jwtUtil.generateToken("u-recien-llegado", "nuevo@ejemplo.test", "CUSTOMER");

        MvcResult result = mvc.perform(get("/api/orders/me").header("X-Auth-Token", newcomer)).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(result).trim()).isEqualTo("[]");
    }

    @Test
    void withoutAValidTokenThereIsNoListAt401() throws Exception {
        assertThat(mvc.perform(get("/api/orders/me")).andReturn().getResponse().getStatus()).isEqualTo(401);
        MvcResult result = mvc.perform(get("/api/orders/me").header("X-Auth-Token", "no-es-un-jwt")).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(401);
        assertThat(body(result)).doesNotContain(A_PRODUCT).doesNotContain(B_PRODUCT);
    }

    // ---------------------------------------------------------------- GET /api/v1/ventas (la lista)

    @Test
    void theVentasListOfAClientHasOnlyTheirOwnSales() throws Exception {
        String body = body(mvc.perform(get("/api/v1/ventas").header("X-Auth-Token", tokenB)).andReturn());

        assertThat(body).contains(B_PRODUCT).doesNotContain(A_PRODUCT).doesNotContain(A_COUPON).doesNotContain("\"id\":101");
    }

    // ---------------------------------------------------------------- pedidos individuales: la propiedad se valida

    @Test
    void clientBCannotReadAnOrderOfClientAByItsId() throws Exception {
        MvcResult result = mvc.perform(get("/api/v1/ventas/101").header("X-Auth-Token", tokenB)).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(404);
        assertThat(body(result)).doesNotContain(A_PRODUCT).doesNotContain(A_COUPON).doesNotContain("11111").doesNotContain(A_NAME);
    }

    @Test
    void clientBCannotReadThePaymentStatusOfAnOrderOfClientA() throws Exception {
        MvcResult result = mvc.perform(get("/api/v1/ventas/101/pago").header("X-Auth-Token", tokenB)).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(404);
        assertThat(body(result)).doesNotContain("idTransaccion").doesNotContain("11111");
    }

    @Test
    void clientBCannotCancelNorSyncAnOrderOfClientAAndNothingIsExecuted() throws Exception {
        MvcResult cancel = mvc.perform(post("/api/v1/ventas/101/cancelacion").header("X-Auth-Token", tokenB)).andReturn();
        MvcResult sync = mvc.perform(post("/api/v1/ventas/101/pago/sincronizacion").header("X-Auth-Token", tokenB)).andReturn();

        assertThat(cancel.getResponse().getStatus()).isEqualTo(404);
        assertThat(sync.getResponse().getStatus()).isEqualTo(404);
        verify(ventaService, never()).cancelarPorSolicitud(any());
        verify(ventaService, never()).sincronizarPago(any());
    }

    @Test
    void anotherClientsOrderAnswersLikeAnOrderThatDoesNotExistSoItsExistenceIsNotRevealed() throws Exception {
        MvcResult someoneElses = mvc.perform(get("/api/v1/ventas/101").header("X-Auth-Token", tokenB)).andReturn();
        MvcResult nonexistent = mvc.perform(get("/api/v1/ventas/999999").header("X-Auth-Token", tokenB)).andReturn();

        assertThat(someoneElses.getResponse().getStatus()).isEqualTo(nonexistent.getResponse().getStatus());
        assertThat(body(someoneElses).replace("101", "N")).isEqualTo(body(nonexistent).replace("999999", "N"));
    }

    @Test
    void anAnonymousGuestCannotReadAnOrderOfARegisteredClient() throws Exception {
        MvcResult result = mvc.perform(get("/api/v1/ventas/101").header("X-Guest-Id", "invitado-ficticio")).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(404);
        assertThat(body(result)).doesNotContain(A_PRODUCT);
    }

    @Test
    void theOwnerAndTheAdministratorCanReadTheOrder() throws Exception {
        MvcResult owner = mvc.perform(get("/api/v1/ventas/101").header("X-Auth-Token", tokenA)).andReturn();
        MvcResult admin = mvc.perform(get("/api/v1/ventas/101").header("X-Auth-Token", tokenAdmin)).andReturn();

        assertThat(owner.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(owner)).contains(A_PRODUCT);
        assertThat(admin.getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    void aGuestCanOnlyReadTheirOwnOrder() throws Exception {
        assertThat(mvc.perform(get("/api/v1/ventas/301").header("X-Guest-Id", "invitado-ficticio")).andReturn().getResponse().getStatus()).isEqualTo(200);
        assertThat(mvc.perform(get("/api/v1/ventas/301").header("X-Guest-Id", "otro-invitado")).andReturn().getResponse().getStatus()).isEqualTo(404);
        assertThat(mvc.perform(get("/api/v1/ventas/301").header("X-Auth-Token", tokenB)).andReturn().getResponse().getStatus()).isEqualTo(404);
    }

    // ---------------------------------------------------------------- utilidades

    private Order order(long id, String userId, String productId, double total, String name, String address, String coupon) {
        Order order = new Order(userId, Instant.parse("2026-11-01T12:00:00Z"), List.of(new Order.OrderItem(productId, 1, total)), total, "COMPLETADA");
        order.id = id;
        order.shippingName = name;
        order.shippingAddress = address;
        order.couponCode = coupon;
        order.idTransaccion = "tx-ficticia-" + id;
        return order;
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private static int occurrences(String text, String piece) {
        int count = 0;
        for (int i = text.indexOf(piece); i >= 0; i = text.indexOf(piece, i + piece.length())) {
            count++;
        }
        return count;
    }
}
