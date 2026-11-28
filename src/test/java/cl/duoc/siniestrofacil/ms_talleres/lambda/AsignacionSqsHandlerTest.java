package cl.duoc.siniestrofacil.ms_talleres.lambda;

import com.amazonaws.services.lambda.runtime.events.SQSBatchResponse;
import com.amazonaws.services.lambda.runtime.events.SQSEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.concurrent.Flow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AsignacionSqsHandlerTest {

    private static final String MENSAJE_VALIDO = """
            {"tipo":"DENUNCIA_REGISTRADA","folio":"A1B2C3D4","rutAsegurado":"19123456-7",
             "patenteVehiculo":"ABCD12","descripcion":"Choque por alcance","campoNuevo":"se ignora"}
            """;

    private HttpClient httpClient;
    private AsignacionSqsHandler handler;

    @BeforeEach
    void setUp() {
        httpClient = mock(HttpClient.class);
        handler = new AsignacionSqsHandler("https://api.ejemplo.com/dev/", "clave-de-prueba", httpClient);
    }

    @Test
    void asignacionCreada_noReportaFallidos_yLlamaALaApiConApiKey() throws Exception {
        responderConStatus(201);

        SQSBatchResponse respuesta = handler.handleRequest(evento(mensaje("m1", MENSAJE_VALIDO)), null);

        assertThat(respuesta.getBatchItemFailures()).isEmpty();
        ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient).send(captor.capture(), any());
        assertThat(captor.getValue().uri().toString()).isEqualTo("https://api.ejemplo.com/dev/api/v1/asignaciones");
        assertThat(captor.getValue().headers().firstValue("x-api-key")).contains("clave-de-prueba");
        assertThat(captor.getValue().method()).isEqualTo("POST");
    }

    @Test
    void denunciaYaAsignada_seConsideraProcesada() throws Exception {
        responderConStatus(409);

        SQSBatchResponse respuesta = handler.handleRequest(evento(mensaje("m1", MENSAJE_VALIDO)), null);

        assertThat(respuesta.getBatchItemFailures()).isEmpty();
    }

    @Test
    void errorDelServidor_devuelveElMensajeALaCola() throws Exception {
        responderConStatus(503);

        SQSBatchResponse respuesta = handler.handleRequest(evento(mensaje("m1", MENSAJE_VALIDO)), null);

        assertThat(respuesta.getBatchItemFailures())
                .extracting(SQSBatchResponse.BatchItemFailure::getItemIdentifier)
                .containsExactly("m1");
    }

    @Test
    void sinTalleresDisponibles_devuelveElMensajeALaCola() throws Exception {
        responderConStatus(422);

        SQSBatchResponse respuesta = handler.handleRequest(evento(mensaje("m1", MENSAJE_VALIDO)), null);

        assertThat(respuesta.getBatchItemFailures()).hasSize(1);
    }

    @Test
    void errorDeRed_devuelveElMensajeALaCola() throws Exception {
        doThrow(new IOException("timeout")).when(httpClient).send(any(), any());

        SQSBatchResponse respuesta = handler.handleRequest(evento(mensaje("m1", MENSAJE_VALIDO)), null);

        assertThat(respuesta.getBatchItemFailures()).hasSize(1);
    }

    @Test
    void datosRechazadosPorLaApi_seReportanComoFallidosParaLlegarALaDlq() throws Exception {
        responderConStatus(400);

        SQSBatchResponse respuesta = handler.handleRequest(evento(mensaje("m1", MENSAJE_VALIDO)), null);

        assertThat(respuesta.getBatchItemFailures()).hasSize(1);
    }

    @Test
    void jsonInvalido_noLlamaALaApi_yQuedaComoFallidoParaLlegarALaDlq() throws Exception {
        SQSBatchResponse respuesta = handler.handleRequest(evento(mensaje("m1", "esto no es json")), null);

        assertThat(respuesta.getBatchItemFailures())
                .extracting(SQSBatchResponse.BatchItemFailure::getItemIdentifier)
                .containsExactly("m1");
        verify(httpClient, never()).send(any(), any());
    }

    @Test
    void mensajeSinFolio_noLlamaALaApi_yQuedaComoFallido() throws Exception {
        SQSBatchResponse respuesta = handler.handleRequest(
                evento(mensaje("m1", """
                        {"tipo":"DENUNCIA_REGISTRADA","patenteVehiculo":"ABCD12"}
                        """)), null);

        assertThat(respuesta.getBatchItemFailures()).hasSize(1);
        verify(httpClient, never()).send(any(), any());
    }

    @Test
    void denunciaSinDescripcion_usaUnaDescripcionPorDefecto() throws Exception {
        responderConStatus(201);

        SQSBatchResponse respuesta = handler.handleRequest(evento(mensaje("m1", """
                {"tipo":"DENUNCIA_REGISTRADA","folio":"A1B2C3D4","patenteVehiculo":"ABCD12"}
                """)), null);

        assertThat(respuesta.getBatchItemFailures()).isEmpty();
        ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient).send(captor.capture(), any());
        assertThat(cuerpoDe(captor.getValue())).contains(AsignacionSqsHandler.DESCRIPCION_POR_DEFECTO);
    }

    @Test
    void loteMixto_soloReportaLosMensajesQueFallaron() throws Exception {
        @SuppressWarnings("unchecked")
        HttpResponse<String> ok = mock(HttpResponse.class);
        when(ok.statusCode()).thenReturn(201);
        @SuppressWarnings("unchecked")
        HttpResponse<String> caido = mock(HttpResponse.class);
        when(caido.statusCode()).thenReturn(500);
        doReturn(ok).doReturn(caido).when(httpClient).send(any(), any());

        SQSBatchResponse respuesta = handler.handleRequest(
                evento(mensaje("m1", MENSAJE_VALIDO), mensaje("m2", MENSAJE_VALIDO)), null);

        assertThat(respuesta.getBatchItemFailures())
                .extracting(SQSBatchResponse.BatchItemFailure::getItemIdentifier)
                .containsExactly("m2");
    }

    /** Lee el cuerpo que el handler envio en la peticion HTTP. */
    private static String cuerpoDe(HttpRequest peticion) {
        StringBuilder cuerpo = new StringBuilder();
        peticion.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer item) {
                cuerpo.append(StandardCharsets.UTF_8.decode(item));
            }

            @Override
            public void onError(Throwable throwable) {
            }

            @Override
            public void onComplete() {
            }
        });
        return cuerpo.toString();
    }

    private void responderConStatus(int status) throws Exception {
        @SuppressWarnings("unchecked")
        HttpResponse<String> respuesta = mock(HttpResponse.class);
        when(respuesta.statusCode()).thenReturn(status);
        when(respuesta.body()).thenReturn("{}");
        doReturn(respuesta).when(httpClient).send(any(), any());
    }

    private static SQSEvent.SQSMessage mensaje(String id, String cuerpo) {
        SQSEvent.SQSMessage mensaje = new SQSEvent.SQSMessage();
        mensaje.setMessageId(id);
        mensaje.setBody(cuerpo);
        return mensaje;
    }

    private static SQSEvent evento(SQSEvent.SQSMessage... mensajes) {
        SQSEvent evento = new SQSEvent();
        evento.setRecords(List.of(mensajes));
        return evento;
    }
}
