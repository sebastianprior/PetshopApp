package com.petshop.app.controller;

import com.petshop.app.config.AdminOnlyInterceptor;
import com.petshop.app.model.Order;
import com.petshop.app.repository.OrderRepository;
import com.petshop.app.repository.ProductRepository;
import com.petshop.app.service.AdminGuard;
import com.petshop.app.service.JwtUtil;
import com.petshop.app.service.VentaService;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * SEC-W05: control de acceso según el rol del usuario.
 *
 * DADO un usuario autenticado con rol CUSTOMER, CUANDO consulta {@code GET /api/orders} (reservado a administradores),
 * ENTONCES el servidor responde 403 y no devuelve información de los pedidos.
 *
 * Dos usuarios ficticios: A (ADMIN) y B (CUSTOMER), con tokens reales emitidos por el JwtUtil del proyecto y enviados en el
 * header real {@code X-Auth-Token}. La autorización se prueba en el backend: el navegador no interviene en ningún momento,
 * así que ocultar botones en la tienda no es lo que protege los datos.
 *
 * Se prueban las dos capas reales: el interceptor {@link AdminOnlyInterceptor} (registrado en {@code AdminOnlyConfig} para
 * {@code /api/**}) y, por separado, el control que el propio controlador hace por dentro (doble control).
 */
class RoleAccessSec05Test {

    private static final String SECRET = "clave-ficticia-sec05-solo-para-tests-0123456789";
    private static final String OTHER_SECRET = "otra-clave-ficticia-sec05-solo-tests-9876543210";

    private static final String ADMIN_ID = "u-admin-sec05";
    private static final String CUSTOMER_ID = "u-cliente-sec05";
    private static final String ORDER_OWNER = "u-otro-comprador-sec05";

    // Datos ficticios de un pedido ajeno que no debe filtrarse
    private static final String SECRET_NAME = "Nombre Ficticio Del Comprador";
    private static final String SECRET_ADDRESS = "Calle Ficticia 4321";

    private JwtUtil jwtUtil;
    private OrderRepository orders;
    private VentaService ventaService;
    private MockMvc fullStack;      // interceptor + controlador (lo que corre en producción)
    private MockMvc controllerOnly; // solo el controlador, sin interceptor
    private String adminToken;      // Usuario A
    private String customerToken;   // Usuario B

    @BeforeEach
    void setUp() {
        jwtUtil = new JwtUtil(SECRET, 60_000);
        adminToken = jwtUtil.generateToken(ADMIN_ID, "admin.sec05@ejemplo.test", "ADMIN");
        customerToken = jwtUtil.generateToken(CUSTOMER_ID, "cliente.sec05@ejemplo.test", "CUSTOMER");

        orders = mock(OrderRepository.class);
        Order order = new Order(ORDER_OWNER, Instant.parse("2026-11-01T12:00:00Z"),
                List.of(new Order.OrderItem("p1", 2, 1500.0)), 3000.0, "COMPLETADA");
        order.id = 77L;
        order.shippingName = SECRET_NAME;
        order.shippingAddress = SECRET_ADDRESS;
        when(orders.findAllByOrderByFechaDesc()).thenReturn(List.of(order));
        when(orders.findAll()).thenReturn(List.of(order));
        when(orders.findById(77L)).thenReturn(java.util.Optional.of(order));
        when(orders.findByUserIdOrderByFechaDesc(CUSTOMER_ID)).thenReturn(List.of());

        ventaService = mock(VentaService.class);
        AdminGuard guard = new AdminGuard(jwtUtil);
        OrderController controller = new OrderController(orders, mock(ProductRepository.class), jwtUtil, guard, ventaService);
        fullStack = MockMvcBuilders.standaloneSetup(controller).addInterceptors(new AdminOnlyInterceptor(guard)).build();
        controllerOnly = MockMvcBuilders.standaloneSetup(controller).build();
    }

    // ---------------------------------------------------------------- el criterio

    @Test
    void theAdminCanListAllOrders() throws Exception {
        MvcResult result = fullStack.perform(get("/api/orders").header("X-Auth-Token", adminToken)).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(result)).contains(SECRET_NAME).contains(SECRET_ADDRESS).contains(ORDER_OWNER);
    }

    @Test
    void theCustomerGets403AndNoOrderData() throws Exception {
        MvcResult result = fullStack.perform(get("/api/orders").header("X-Auth-Token", customerToken)).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(403);
        assertNoOrderData(body(result));
        assertThat(body(result)).contains("Requiere permisos de administrador");
    }

    @Test
    void theSameCustomerIsBlockedByTheControllerItselfEvenWithoutTheInterceptor() throws Exception {
        // Doble control: si el interceptor faltara, el propio controlador igual rechaza
        MvcResult result = controllerOnly.perform(get("/api/orders").header("X-Auth-Token", customerToken)).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(403);
        assertNoOrderData(body(result));
        verifyNoInteractions(ventaService);
    }

    @Test
    void theCustomerRepositoryIsNeverQueriedForAnAdminRequest() throws Exception {
        fullStack.perform(get("/api/orders").header("X-Auth-Token", customerToken));

        org.mockito.Mockito.verify(orders, org.mockito.Mockito.never()).findAllByOrderByFechaDesc();
        org.mockito.Mockito.verify(orders, org.mockito.Mockito.never()).findAll();
    }

    // ---------------------------------------------------------------- 401 (sin sesión) distinto de 403 (sin permiso)

    @Test
    void withoutAValidSessionTheAnswerIs401NotAnythingElse() throws Exception {
        for (String token : new String[] {null, "", "no-es-un-jwt", foreignToken("ADMIN"), tamperedToAdmin()}) {
            var request = get("/api/orders");
            if (token != null) {
                request = request.header("X-Auth-Token", token);
            }
            MvcResult result = fullStack.perform(request).andReturn();

            assertThat(result.getResponse().getStatus()).as("token=%s", token == null ? "(sin header)" : "[" + token.length() + " caracteres]").isEqualTo(401);
            assertNoOrderData(body(result));
        }
    }

    @Test
    void aCustomerCannotBecomeAdminByEditingTheRoleInsideTheToken() throws Exception {
        // La autorización depende del rol firmado dentro del token: cambiarlo a mano invalida la firma
        MvcResult result = fullStack.perform(get("/api/orders").header("X-Auth-Token", tamperedToAdmin())).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(401);
        assertNoOrderData(body(result));
    }

    @Test
    void aTokenWithoutRoleOrWithAnUnknownRoleIsNotAdmin() throws Exception {
        String noRole = Jwts.builder().subject(CUSTOMER_ID).issuedAt(new Date()).expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();

        assertThat(fullStack.perform(get("/api/orders").header("X-Auth-Token", noRole)).andReturn().getResponse().getStatus()).isEqualTo(403);
        assertThat(fullStack.perform(get("/api/orders").header("X-Auth-Token", jwtUtil.generateToken("u-x", "x@ejemplo.test", "admin")))
                .andReturn().getResponse().getStatus()).as("el rol distingue mayúsculas: 'admin' no es 'ADMIN'").isEqualTo(403);
    }

    // ---------------------------------------------------------------- el cliente sigue pudiendo lo que le corresponde

    @Test
    void theCustomerCanStillReadTheirOwnOrders() throws Exception {
        MvcResult result = fullStack.perform(get("/api/orders/me").header("X-Auth-Token", customerToken)).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertNoOrderData(body(result));   // sus pedidos son una lista vacía: nunca aparece el pedido de otra persona
    }

    // ---------------------------------------------------------------- otras operaciones de administrador sobre pedidos

    @Test
    void theCustomerCannotReadStatsNorChangeAnOrderStatus() throws Exception {
        MvcResult stats = fullStack.perform(get("/api/orders/stats").header("X-Auth-Token", customerToken)).andReturn();
        MvcResult status = fullStack.perform(put("/api/orders/77/status").header("X-Auth-Token", customerToken)
                .contentType(MediaType.APPLICATION_JSON).content("{\"estado\":\"CANCELADA\"}")).andReturn();

        assertThat(stats.getResponse().getStatus()).isEqualTo(403);
        assertThat(status.getResponse().getStatus()).isEqualTo(403);
        verifyNoInteractions(ventaService);   // no se llegó a cambiar nada
    }

    @Test
    void theCustomerGets403EvenWithAMalformedBody() throws Exception {
        MvcResult result = fullStack.perform(put("/api/orders/77/status").header("X-Auth-Token", customerToken)
                .contentType(MediaType.APPLICATION_JSON).content("esto no es json")).andReturn();

        assertThat(result.getResponse().getStatus()).as("el rol se controla antes de leer el cuerpo").isEqualTo(403);
    }

    // ---------------------------------------------------------------- utilidades

    private static void assertNoOrderData(String body) {
        assertThat(body).doesNotContain(SECRET_NAME).doesNotContain(SECRET_ADDRESS).doesNotContain(ORDER_OWNER).doesNotContain("COMPLETADA");
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    /** Token firmado con otra clave y rol ADMIN: lo emitiría alguien que no es este servidor. */
    private static String foreignToken(String role) {
        return Jwts.builder().subject("u-impostor").claim("role", role).issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(Keys.hmacShaKeyFor(OTHER_SECRET.getBytes(StandardCharsets.UTF_8))).compact();
    }

    /** Token legítimo de un CUSTOMER con el payload cambiado a mano para decir ADMIN, conservando la firma original. */
    private String tamperedToAdmin() {
        String[] parts = customerToken.split("\\.");
        String payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8).replace("\"CUSTOMER\"", "\"ADMIN\"");
        assertThat(payload).contains("\"ADMIN\"");
        return parts[0] + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + "." + parts[2];
    }
}
