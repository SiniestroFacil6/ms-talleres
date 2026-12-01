package cl.duoc.siniestrofacil.ms_talleres.cliente;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PolizasClientTest {

    private static final String VIGENTE = """
            {"patenteVehiculo":"ABCD12","fechaConsulta":"2026-12-01","vigente":true,
             "numeroPoliza":"POL-74D63F54","estado":"ACTIVA","deducible":150000.00,
             "coberturas":[{"id":1,"tipo":"DANOS_PROPIOS","montoMaximo":15000000.00}]}""";
    private static final String NO_VIGENTE = """
            {"patenteVehiculo":"ZZZZ99","fechaConsulta":"2026-12-01","vigente":false,
             "motivo":"El vehículo no tiene pólizas registradas"}""";

    private HttpClient httpClient;
    private PolizasClient cliente;

    @BeforeEach
    void setUp() {
        httpClient = mock(HttpClient.class);
        cliente = new PolizasClient("https://polizas.ejemplo.com/dev/", "clave-polizas", Duration.ofSeconds(5), httpClient);
    }

    @Test
    void polizaVigente_devuelveVigenteYLlamaConApiKey() throws Exception {
        responder(200, VIGENTE);

        VigenciaPoliza vigencia = cliente.consultarVigencia("ABCD12");

        assertThat(vigencia.vigente()).isTrue();
        assertThat(vigencia.numeroPoliza()).isEqualTo("POL-74D63F54");
        ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient).send(captor.capture(), any());
        assertThat(captor.getValue().uri().toString())
                .isEqualTo("https://polizas.ejemplo.com/dev/api/v2/polizas/vigencia?patente=ABCD12");
        assertThat(captor.getValue().headers().firstValue("x-api-key")).contains("clave-polizas");
        assertThat(captor.getValue().method()).isEqualTo("GET");
    }

    @Test
    void polizaNoVigente_devuelveElMotivo() throws Exception {
        responder(200, NO_VIGENTE);

        VigenciaPoliza vigencia = cliente.consultarVigencia("ZZZZ99");

        assertThat(vigencia.vigente()).isFalse();
        assertThat(vigencia.motivo()).isEqualTo("El vehículo no tiene pólizas registradas");
    }

    @Test
    void sinApiKey_noEnviaElHeader() throws Exception {
        // En Docker Compose / Swarm ms-polizas se llama por la red interna, sin API Gateway
        cliente = new PolizasClient("http://ms-polizas:8084", "", Duration.ofSeconds(5), httpClient);
        responder(200, VIGENTE);

        cliente.consultarVigencia("ABCD12");

        ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient).send(captor.capture(), any());
        assertThat(captor.getValue().uri().toString())
                .isEqualTo("http://ms-polizas:8084/api/v2/polizas/vigencia?patente=ABCD12");
        assertThat(captor.getValue().headers().firstValue("x-api-key")).isEmpty();
    }

    @Test
    void polizasRespondeError_lanza503() throws Exception {
        responder(403, "{\"message\":\"Forbidden\"}");

        assertThatThrownBy(() -> cliente.consultarVigencia("ABCD12"))
                .isInstanceOf(ResponseStatusException.class)
                .hasFieldOrPropertyWithValue("statusCode", HttpStatus.SERVICE_UNAVAILABLE)
                .hasMessageContaining("HTTP 403");
    }

    @Test
    void polizasNoResponde_lanza503() throws Exception {
        doThrow(new IOException("Connection refused")).when(httpClient).send(any(), any());

        assertThatThrownBy(() -> cliente.consultarVigencia("ABCD12"))
                .isInstanceOf(ResponseStatusException.class)
                .hasFieldOrPropertyWithValue("statusCode", HttpStatus.SERVICE_UNAVAILABLE)
                .hasMessageContaining("Connection refused");
    }

    @Test
    void respuestaIlegible_lanza503() throws Exception {
        responder(200, "<html>no es json</html>");

        assertThatThrownBy(() -> cliente.consultarVigencia("ABCD12"))
                .isInstanceOf(ResponseStatusException.class)
                .hasFieldOrPropertyWithValue("statusCode", HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test
    void sinUrlConfigurada_lanza503SinLlamar() throws Exception {
        cliente = new PolizasClient(" ", "", Duration.ofSeconds(5), httpClient);

        assertThatThrownBy(() -> cliente.consultarVigencia("ABCD12"))
                .isInstanceOf(ResponseStatusException.class)
                .hasFieldOrPropertyWithValue("statusCode", HttpStatus.SERVICE_UNAVAILABLE)
                .hasMessageContaining("POLIZAS_API_URL");
        verify(httpClient, never()).send(any(), any());
    }

    private void responder(int status, String cuerpo) throws Exception {
        @SuppressWarnings("unchecked")
        HttpResponse<String> respuesta = mock(HttpResponse.class);
        when(respuesta.statusCode()).thenReturn(status);
        when(respuesta.body()).thenReturn(cuerpo);
        doReturn(respuesta).when(httpClient).send(any(), any());
    }
}
